.PHONY: help dev-tools dev-tools-check docs-lint arch-check license-check script-test rust-lint rust-test lint test ci tv-ota tv-smoke

PYTHON ?= python3
CARGO ?= $(shell command -v cargo 2>/dev/null || echo $(HOME)/.cargo/bin/cargo)

help:
	@echo "Frama engineering entrypoints:"
	@echo "  make dev-tools        Generate local gitignored IDE/Agent rules from AGENTS.md"
	@echo "  make dev-tools-check  Verify local IDE/Agent rules match AGENTS.md"
	@echo "  make docs-lint        Validate docs topology, statuses, line limits, links & anti-poison"
	@echo "  make arch-check       Validate static architecture boundaries & secret logging redlines"
	@echo "  make license-check    Validate Rust transitive crate licenses against core/deny.toml (MPL-2.0)"
	@echo "  make script-test      Run unit tests for engineering guardrail scripts"
	@echo "  make lint             Run all static checks (docs-lint + arch-check + rust-lint if present)"
	@echo "  make test             Run all unit tests (script-test + rust-test if present)"
	@echo "  make ci               Full local CI gate (lint + test)"
	@echo "  make tv-ota           Serve local Release APK over LAN for 1-click TV in-app update"
	@echo "  make tv-smoke         Run muted remote ADB smoke check on TV (TV_TARGET=... [TV_MAC=...] [APK=...])"

dev-tools:
	$(PYTHON) scripts/setup-dev-tools.py

dev-tools-check:
	$(PYTHON) scripts/setup-dev-tools.py --check

docs-lint:
	$(PYTHON) scripts/check-docs-layout.py

arch-check:
	$(PYTHON) scripts/check-arch-guards.py

license-check:
	$(PYTHON) scripts/check-rust-licenses.py

script-test:
	$(PYTHON) -m unittest discover -s scripts -p "test_*.py" -v

rust-lint:
	@if [ -f core/Cargo.toml ]; then \
		$(CARGO) fmt --manifest-path core/Cargo.toml --all -- --check && \
		$(CARGO) clippy --manifest-path core/Cargo.toml --workspace --all-targets -- -D warnings; \
	else \
		echo "rust-lint: core/Cargo.toml not initialized yet (skipping until M1)."; \
	fi

rust-test:
	@if [ -f core/Cargo.toml ]; then \
		$(CARGO) test --manifest-path core/Cargo.toml --workspace; \
	else \
		echo "rust-test: core/Cargo.toml not initialized yet (skipping until M1)."; \
	fi

lint: docs-lint arch-check license-check rust-lint

test: script-test rust-test

ci: lint test

tv-ota:
	$(PYTHON) scripts/serve-lan-ota.py

tv-smoke:
	$(PYTHON) scripts/tv-smoke.py \
		$(if $(TV_TARGET),--target "$(TV_TARGET)",) \
		$(if $(TV_MAC),--mac "$(TV_MAC)",) \
		$(if $(APK),--apk "$(APK)",) \
		$(if $(TV_SMOKE_ARGS),$(TV_SMOKE_ARGS),)
