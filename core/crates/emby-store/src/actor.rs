use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{mpsc, Mutex};
use std::thread::{self, JoinHandle};

use tokio::sync::oneshot;

use crate::StoreError;

const ACTOR_QUEUE_CAPACITY: usize = 256;

type ActorJob<T> = Box<dyn FnOnce(&mut T) + Send + 'static>;

/// Single-writer dedicated OS thread actor owning the SQLite `Connection`.
///
/// Design invariants:
/// - Eliminates `Mutex<Connection>` locking on Tokio worker threads.
/// - Serializes all SQLite reads/writes on a single WAL-configured connection (zero `SQLITE_BUSY`).
/// - Supports both non-blocking async callers (`run`) via `tokio::sync::oneshot` and synchronous
///   callers (`exec_sync`) for initialization and unit tests.
/// - Drains all queued writes gracefully in `Drop` before joining the worker thread so exit-time
///   playback `Stopped` writes are never lost.
pub(crate) struct DbActor<T: Send + 'static> {
    tx: Mutex<Option<mpsc::SyncSender<ActorJob<T>>>>,
    worker: Mutex<Option<JoinHandle<()>>>,
}

impl<T: Send + 'static> DbActor<T> {
    pub(crate) fn spawn<Init>(name: &str, init: Init) -> Result<Self, StoreError>
    where
        Init: FnOnce() -> Result<T, StoreError> + Send + 'static,
    {
        let (tx, rx) = mpsc::sync_channel::<ActorJob<T>>(ACTOR_QUEUE_CAPACITY);
        let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<(), StoreError>>(1);

        let handle = thread::Builder::new()
            .name(name.to_string())
            .spawn(move || {
                let mut state = match init() {
                    Ok(s) => {
                        let _ = ready_tx.send(Ok(()));
                        s
                    }
                    Err(err) => {
                        let _ = ready_tx.send(Err(err));
                        return;
                    }
                };

                while let Ok(job) = rx.recv() {
                    let _ = catch_unwind(AssertUnwindSafe(|| {
                        job(&mut state);
                    }));
                }
                // `state` drops cleanly here after draining all queued jobs.
            })
            .map_err(|e| StoreError::InvalidOperation(format!("failed to spawn db actor: {e}")))?;

        match ready_rx.recv() {
            Ok(Ok(())) => Ok(Self {
                tx: Mutex::new(Some(tx)),
                worker: Mutex::new(Some(handle)),
            }),
            Ok(Err(err)) => {
                let _ = handle.join();
                Err(err)
            }
            Err(_) => {
                let _ = handle.join();
                Err(StoreError::ActorClosed)
            }
        }
    }

    fn clone_sender(&self) -> Result<mpsc::SyncSender<ActorJob<T>>, StoreError> {
        let guard = self.tx.lock().map_err(|_| StoreError::LockPoisoned)?;
        guard.as_ref().cloned().ok_or(StoreError::ActorClosed)
    }

    /// Executes a database closure synchronously on the single-writer actor thread.
    pub(crate) fn exec_sync<F, R>(&self, f: F) -> Result<R, StoreError>
    where
        F: FnOnce(&mut T) -> Result<R, StoreError> + Send + 'static,
        R: Send + 'static,
    {
        let tx = self.clone_sender()?;
        let (resp_tx, resp_rx) = mpsc::sync_channel(1);
        let job: ActorJob<T> = Box::new(move |state| {
            let res = f(state);
            let _ = resp_tx.send(res);
        });
        tx.send(job).map_err(|_| StoreError::ActorClosed)?;
        resp_rx.recv().map_err(|_| StoreError::ActorClosed)?
    }

    /// Executes a database closure asynchronously without blocking Tokio worker threads.
    pub(crate) async fn run<F, R>(&self, f: F) -> Result<R, StoreError>
    where
        F: FnOnce(&mut T) -> Result<R, StoreError> + Send + 'static,
        R: Send + 'static,
    {
        let tx = self.clone_sender()?;
        let (resp_tx, resp_rx) = oneshot::channel();
        let job: ActorJob<T> = Box::new(move |state| {
            let res = f(state);
            let _ = resp_tx.send(res);
        });

        match tx.try_send(job) {
            Ok(()) => {}
            Err(mpsc::TrySendError::Disconnected(_)) => return Err(StoreError::ActorClosed),
            Err(mpsc::TrySendError::Full(job)) => {
                // Rare backpressure burst: park send on Tokio blocking pool instead of blocking worker.
                tokio::task::spawn_blocking(move || tx.send(job))
                    .await
                    .map_err(|_| StoreError::ActorClosed)?
                    .map_err(|_| StoreError::ActorClosed)?;
            }
        }

        resp_rx.await.map_err(|_| StoreError::ActorClosed)?
    }
}

impl<T: Send + 'static> Drop for DbActor<T> {
    fn drop(&mut self) {
        // Close channel first so the worker drains all queued writes and exits cleanly.
        if let Ok(mut guard) = self.tx.lock() {
            let _ = guard.take();
        }
        if let Ok(mut guard) = self.worker.lock() {
            if let Some(handle) = guard.take() {
                if handle.thread().id() != thread::current().id() {
                    let _ = handle.join();
                }
            }
        }
    }
}
