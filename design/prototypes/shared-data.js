/* Frama 帧影 · 全端高保真原型共享领域引擎、脱敏片库与矢量图标真源
 * 单一真源：通过 sync-prototypes.py 自动内联至 index.html / android-mobile.html / macos-app.html / ios-app.html
 */
window.FRAMA_DATA = (function () {
  let logoUidSeq = 0;

  function renderLogoSvg(uid) {
    const id = uid || ('frama-logo-' + (++logoUidSeq));
    return `<svg viewBox="0 0 1024 1024" aria-hidden="true" focusable="false">
      <defs>
        <linearGradient id="${id}-bg" x1="0%" y1="0%" x2="100%" y2="100%">
          <stop offset="0%" stop-color="#1E1D1E"/>
          <stop offset="100%" stop-color="#121112"/>
        </linearGradient>
        <linearGradient id="${id}-grad" x1="16%" y1="14%" x2="84%" y2="86%">
          <stop offset="0%" stop-color="#FFD166"/>
          <stop offset="32%" stop-color="#FF8C32"/>
          <stop offset="66%" stop-color="#FF4B3E"/>
          <stop offset="100%" stop-color="#B91C4A"/>
        </linearGradient>
      </defs>
      <rect width="1024" height="1024" rx="224" fill="url(#${id}-bg)"/>
      <path d="M 260 755 L 260 308 A 68 68 0 0 1 328 240 L 444 240 Q 496 240 536 273.2 L 777.8 473.7 Q 824 512 777.8 550.3 L 554.5 735.5 Q 496 784 496 708 L 496 558 Q 496 512 450 512 L 416 512"
        fill="none" stroke="url(#${id}-grad)" stroke-width="112" stroke-linecap="round" stroke-linejoin="round"/>
    </svg>`;
  }

  /* 确定性 21x21 矢量矩阵二维码：仅限 Android TV 被配服端展示供手机扫码推送配置，手机/平板/Mac 严禁使用 */
  function buildTvPairingQrSvg() {
    const size = 21;
    const modules = Array.from({ length: size }, () => Array(size).fill(0));
    function finder(ox, oy) {
      for (let y = 0; y < 7; y++) {
        for (let x = 0; x < 7; x++) {
          const border = x === 0 || y === 0 || x === 6 || y === 6;
          const center = x >= 2 && x <= 4 && y >= 2 && y <= 4;
          modules[oy + y][ox + x] = (border || center) ? 1 : 0;
        }
      }
    }
    finder(0, 0);
    finder(size - 7, 0);
    finder(0, size - 7);
    let seed = 0x5f3759df;
    for (let y = 0; y < size; y++) {
      for (let x = 0; x < size; x++) {
        const inFinder = (x < 8 && y < 8) || (x >= size - 8 && y < 8) || (x < 8 && y >= size - 8);
        if (inFinder) continue;
        if (x === 6 || y === 6) {
          modules[y][x] = ((x + y) % 2 === 0) ? 1 : 0;
          continue;
        }
        seed = (seed * 1664525 + 1013904223) >>> 0;
        modules[y][x] = (seed >>> 30) & 1;
      }
    }
    const rects = [];
    for (let y = 0; y < size; y++) {
      for (let x = 0; x < size; x++) {
        if (modules[y][x]) {
          rects.push(`<rect x="${x + 2}" y="${y + 2}" width="0.92" height="0.92" rx="0.18" fill="#0A0A0E"/>`);
        }
      }
    }
    return `<svg viewBox="0 0 ${size + 4} ${size + 4}" role="img" aria-label="Android TV 局域网配服二维码（供手机扫描推送配置）"><rect width="${size + 4}" height="${size + 4}" rx="1.6" fill="#F4F4F8"/>${rects.join('')}</svg>`;
  }

  const TV_PAIRING_QR_SVG = buildTvPairingQrSvg();

  const ICONS = {
    home: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 10.5 12 3l9 7.5"/><path d="M5.5 9.5V20a1 1 0 0 0 1 1h4v-6h3v6h4a1 1 0 0 0 1-1V9.5"/></svg>',
    homeFilled: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M11.23 3.24a1.2 1.2 0 0 1 1.54 0l8.2 6.84a1 1 0 0 1 .36.77V19.6a1.4 1.4 0 0 1-1.4 1.4H14.5v-5.8a1 1 0 0 0-1-1h-3a1 1 0 0 0-1 1V21H4.07a1.4 1.4 0 0 1-1.4-1.4v-8.75a1 1 0 0 1 .36-.77l8.2-6.84Z"/></svg>',
    library: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="7.5" height="7.5" rx="1.8"/><rect x="13.5" y="4" width="7.5" height="7.5" rx="1.8"/><rect x="3" y="13.5" width="7.5" height="7.5" rx="1.8"/><rect x="13.5" y="13.5" width="7.5" height="7.5" rx="1.8"/></svg>',
    libraryFilled: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><rect x="3" y="4" width="7.5" height="7.5" rx="2"/><rect x="13.5" y="4" width="7.5" height="7.5" rx="2"/><rect x="3" y="13.5" width="7.5" height="7.5" rx="2"/><rect x="13.5" y="13.5" width="7.5" height="7.5" rx="2"/></svg>',
    search: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.8-3.8"/></svg>',
    settings: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="3.2"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09a1.65 1.65 0 0 0-1-1.51 1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09a1.65 1.65 0 0 0 1.51-1 1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33h.08a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82v.08a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1Z"/></svg>',
    play: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M7.5 5.4a1.2 1.2 0 0 1 1.83-1.02l10.2 6.6a1.2 1.2 0 0 1 0 2.04l-10.2 6.6A1.2 1.2 0 0 1 7.5 18.6V5.4Z"/></svg>',
    pause: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><rect x="6.5" y="5" width="4" height="14" rx="1.2"/><rect x="13.5" y="5" width="4" height="14" rx="1.2"/></svg>',
    star: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 2.8 14.8 8.5l6.3.9-4.55 4.44 1.08 6.26L12 17.15 6.37 20.1l1.08-6.26L2.9 9.4l6.3-.9L12 2.8Z"/></svg>',
    heart: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 20.4s-7.5-4.8-9.2-9.2C1.6 8 3.6 4.8 7 4.8c2 0 3.7 1.1 5 2.8 1.3-1.7 3-2.8 5-2.8 3.4 0 5.4 3.2 4.2 6.4-1.7 4.4-9.2 9.2-9.2 9.2Z"/></svg>',
    heartFilled: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 20.4s-7.5-4.8-9.2-9.2C1.6 8 3.6 4.8 7 4.8c2 0 3.7 1.1 5 2.8 1.3-1.7 3-2.8 5-2.8 3.4 0 5.4 3.2 4.2 6.4-1.7 4.4-9.2 9.2-9.2 9.2Z"/></svg>',
    check: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m5 12.5 4.5 4.5L19 7.5"/></svg>',
    plus: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M12 5v14M5 12h14"/></svg>',
    back: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M15 18 9 12l6-6"/></svg>',
    chevronRight: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m9 6 6 6-6 6"/></svg>',
    chevronDown: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>',
    server: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="6.5" rx="1.8"/><rect x="3" y="13.5" width="18" height="6.5" rx="1.8"/><circle cx="7" cy="7.25" r="1" fill="currentColor" stroke="none"/><circle cx="7" cy="16.75" r="1" fill="currentColor" stroke="none"/></svg>',
    shield: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3 4.5 6.2v5.4c0 5 3.2 8.7 7.5 9.9 4.3-1.2 7.5-4.9 7.5-9.9V6.2L12 3Z"/></svg>',
    subtitle: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="2.5" y="5" width="19" height="14" rx="2.5"/><path d="M6.5 13h4.5M13.5 13h4M6.5 16h3M11.5 16h6"/></svg>',
    audio: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M11 5 6.5 9H3.5v6h3L11 19V5Z"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/><path d="M18.5 5.8a8.5 8.5 0 0 1 0 12.4"/></svg>',
    audioMute: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M11 5 6.5 9H3.5v6h3L11 19V5Z"/><path d="m16 9.5 5 5m0-5-5 5"/></svg>',
    speed: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4.5 17.5A9 9 0 1 1 19.5 17.5"/><path d="m12 13 4.2-4.2"/><circle cx="12" cy="13" r="1.4" fill="currentColor"/></svg>',
    pip: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4.5" width="18" height="15" rx="2.2"/><rect x="11.5" y="11" width="7" height="5.5" rx="1" fill="currentColor" stroke="none"/></svg>',
    cast: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 18.5a1.5 1.5 0 0 1 1.5 1.5"/><path d="M3 14.5A5.5 5.5 0 0 1 8.5 20"/><path d="M3 10.5A9.5 9.5 0 0 1 12.5 20"/><path d="M3 7V5.8A1.8 1.8 0 0 1 4.8 4h14.4A1.8 1.8 0 0 1 21 5.8v12.4a1.8 1.8 0 0 1-1.8 1.8H16"/></svg>',
    airplay: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 17H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-1"/><path d="m12 15 5 6H7l5-6Z" fill="currentColor" stroke="none"/></svg>',
    lock: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="11" width="14" height="10" rx="2"/><path d="M8 11V7.5a4 4 0 0 1 8 0V11"/></svg>',
    sun: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2.5v2.2M12 19.3v2.2M4.9 4.9l1.6 1.6M17.5 17.5l1.6 1.6M2.5 12h2.2M19.3 12h2.2M4.9 19.1l1.6-1.6M17.5 6.5l1.6-1.6"/></svg>',
    scan: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 8V5.5A1.5 1.5 0 0 1 5.5 4H8M16 4h2.5A1.5 1.5 0 0 1 20 5.5V8M20 16v2.5a1.5 1.5 0 0 1-1.5 1.5H16M8 20H5.5A1.5 1.5 0 0 1 4 18.5V16"/><path d="M5 12h14"/></svg>',
    wifi: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2.5 9.5a13.5 13.5 0 0 1 19 0"/><path d="M6 13a8.8 8.8 0 0 1 12 0"/><path d="M9.5 16.5a4.2 4.2 0 0 1 5 0"/><circle cx="12" cy="19.2" r="1" fill="currentColor" stroke="none"/></svg>',
    clipboard: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="8" y="3" width="8" height="3.5" rx="1"/><path d="M8 4.8H6a2 2 0 0 0-2 2v12.2a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V6.8a2 2 0 0 0-2-2h-2"/></svg>',
    moon: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 14.5A8 8 0 1 1 9.5 4a6.4 6.4 0 0 0 10.5 10.5Z"/></svg>',
    pin: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m14.5 4.5 5 5-2 2-1.5-.5-3.8 3.8.8 2.2-1.5 1.5-3.2-3.2-4.3 4.3"/><path d="m14.5 4.5-2 2 .5 1.5-3.8 3.8-2.2-.8-1.5 1.5 3.2 3.2"/></svg>',
    camera: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 8.5A2 2 0 0 1 6 6.5h2.2l1.3-2h5l1.3 2H18a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-9Z"/><circle cx="12" cy="12.8" r="3.2"/></svg>',
    crop: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6.5 3v12.5A2 2 0 0 0 8.5 17.5H21"/><path d="M3 6.5h12.5A2 2 0 0 1 17.5 8.5V21"/></svg>',
    fileText: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M6 3.5h8l4.5 4.5V19a1.8 1.8 0 0 1-1.8 1.8H6A1.8 1.8 0 0 1 4.2 19V5.3A1.8 1.8 0 0 1 6 3.5Z"/><path d="M14 3.5V8h4.5M8 12.5h8M8 16h5.5"/></svg>',
    externalLink: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M14 4h6v6M10 14 20 4"/><path d="M18 13v5a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h5"/></svg>',
    trash: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 6.5h16M9.5 4h5M7 6.5l.8 12.2a1.8 1.8 0 0 0 1.8 1.8h4.8a1.8 1.8 0 0 0 1.8-1.8L17 6.5"/><path d="M10 10.5v6M14 10.5v6"/></svg>',
    headphones: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 13a8 8 0 0 1 16 0"/><rect x="3" y="13" width="4" height="6.5" rx="1.6"/><rect x="17" y="13" width="4" height="6.5" rx="1.6"/></svg>',
    eye: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6Z"/><circle cx="12" cy="12" r="2.6"/></svg>',
    eyeOff: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m3 3 18 18"/><path d="M10.6 6.2A9.8 9.8 0 0 1 12 6c6 0 9.5 6 9.5 6a16.4 16.4 0 0 1-3.2 3.8M6.6 6.6C4 8.4 2.5 12 2.5 12s3.5 6 9.5 6c1.5 0 2.9-.3 4.1-.9"/></svg>',
    share: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 4v11m0-11-4 4m4-4 4 4"/><path d="M5 13v5a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-5"/></svg>',
    cloud: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7.5 18.5h10a4 4 0 0 0 .8-7.9A5.5 5.5 0 0 0 7.6 8.8 4.2 4.2 0 0 0 7.5 18.5Z"/></svg>',
    moreHorizontal: '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="6" cy="12" r="1.7"/><circle cx="12" cy="12" r="1.7"/><circle cx="18" cy="12" r="1.7"/></svg>',
    users: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="9" cy="8.5" r="3.2"/><path d="M3 19.5c.8-3.2 3.2-4.8 6-4.8s5.2 1.6 6 4.8"/><circle cx="17" cy="9.5" r="2.5"/><path d="M16.5 15.2c2.1.3 3.8 1.6 4.5 4.3"/></svg>',
    sliders: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 7h16M4 17h16"/><circle cx="9" cy="7" r="2.2" fill="#070709"/><circle cx="15" cy="17" r="2.2" fill="#070709"/></svg>',
    download: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 4v11m0 0-4-4m4 4 4-4"/><path d="M4 18.5v.8A1.7 1.7 0 0 0 5.7 21h12.6a1.7 1.7 0 0 0 1.7-1.7v-.8"/></svg>',
    skipForward: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 6.5v11l8-5.5-8-5.5Z" fill="currentColor" stroke="none"/><path d="M13 6.5v11l8-5.5-8-5.5Z" fill="currentColor" stroke="none"/></svg>',
    nextEpisode: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5.5 6.5v11l9-5.5-9-5.5Z" fill="currentColor" stroke="none"/><path d="M17.5 6.5v11" stroke-width="2.2"/></svg>',
    rewind10: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M11 6.5A7.5 7.5 0 1 1 4.5 14"/><path d="M11 3.5 7.5 6.5 11 9.5"/></svg>',
    forward10: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M13 6.5A7.5 7.5 0 1 0 19.5 14"/><path d="M13 3.5 16.5 6.5 13 9.5"/></svg>',
    film: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4.5" width="18" height="15" rx="2"/><path d="M7.5 4.5v15M16.5 4.5v15M3 9.5h4.5M3 14.5h4.5M16.5 9.5H21M16.5 14.5H21"/></svg>',
    tv: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="2.5" y="5" width="19" height="13" rx="2.2"/><path d="M8.5 21h7"/></svg>',
    spark: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v4M12 17v4M4.8 7.2l2.8 2.8M16.4 14l2.8 2.8M3 12h4M17 12h4M4.8 16.8 7.6 14M16.4 10l2.8-2.8"/></svg>',
    globe: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3a13.5 13.5 0 0 1 0 18M12 3a13.5 13.5 0 0 0 0 18"/></svg>',
    close: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18"/></svg>',
    info: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 11v5"/><circle cx="12" cy="7.8" r=".9" fill="currentColor" stroke="none"/></svg>',
    fullscreen: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 9V5.5A1.5 1.5 0 0 1 5.5 4H9M15 4h3.5A1.5 1.5 0 0 1 20 5.5V9M20 15v3.5a1.5 1.5 0 0 1-1.5 1.5H15M9 20H5.5A1.5 1.5 0 0 1 4 18.5V15"/></svg>',
    episodes: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="4" y="6" width="16" height="12" rx="2"/><path d="M8 3.5h8M9.5 10v4l4-2-4-2Z"/></svg>',
    sidebar: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4" width="18" height="16" rx="2.2"/><path d="M9.5 4v16"/></svg>',
    command: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7.5 9A2.5 2.5 0 1 1 10 6.5V17.5A2.5 2.5 0 1 1 7.5 15H16.5A2.5 2.5 0 1 1 14 17.5V6.5A2.5 2.5 0 1 1 16.5 9H7.5Z"/></svg>',
    phone: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="6.5" y="2.5" width="11" height="19" rx="2.5"/><path d="M10.5 18h3"/></svg>',
    tablet: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="4.5" width="18" height="15" rx="2.2"/><path d="M10.5 16.8h3"/></svg>',
    laptop: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="4" y="5" width="16" height="11" rx="1.8"/><path d="M2 19h20"/></svg>',
    copy: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="9" width="11" height="11" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>',
    warning: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.5 2.8 19.5h18.4L12 3.5Z"/><path d="M12 9.5v4.5"/><circle cx="12" cy="16.8" r=".9" fill="currentColor" stroke="none"/></svg>'
  };

  /* 个人设备默认「个人空间」，儿童模式按需开启并严格隔离片库、历史与离线缓存 */
  const PROFILES = [
    { id: 'personal', name: '个人空间', subtitle: '4 台服务器已保存 · 独立进度与离线缓存', badge: '主力空间', kidSafe: false, defaultServerId: 'srv-emby' },
    { id: 'kids', name: '儿童模式', subtitle: '仅展示适龄动画与纪录片 · 家长保护已隔离', badge: '家长保护', kidSafe: true, defaultServerId: 'srv-emby' }
  ];

  const PROTOCOL_META = {
    Emby: { color: '#52B54B', defaultPort: 8920, onlineSubtitles: true, defaultItems: ['orbital-horizon', 'neon-rain', 'desert-eclipse', 'shanghai-amber', 'nordic-fjord', 'sky-railway'] },
    Jellyfin: { color: '#A47DFB', defaultPort: 8096, onlineSubtitles: true, defaultItems: ['desert-eclipse', 'orbital-horizon', 'nordic-fjord', 'sky-railway'] },
    Plex: { color: '#F0AD14', defaultPort: 32400, onlineSubtitles: false, defaultItems: ['neon-rain', 'shanghai-amber', 'nordic-fjord'] },
    fnOS: { color: '#5CA4FF', defaultPort: 5666, onlineSubtitles: false, defaultItems: ['shanghai-amber', 'sky-railway', 'nordic-fjord'] }
  };

  /* 四服差异化片库（移动与桌面端完全跟随系统网络与分流规则，不做 App 内独立代理配置） */
  const SERVERS = [
    {
      id: 'srv-emby',
      name: '家庭影院主服',
      protocol: 'Emby',
      color: '#52B54B',
      endpoint: 'https://cinema.home.example:8920',
      routeLabel: '家庭光纤直连',
      latencyMs: 14,
      onlineSubtitles: true,
      builtin: true,
      libraryCount: 4,
      itemIds: ['orbital-horizon', 'neon-rain', 'desert-eclipse', 'shanghai-amber', 'nordic-fjord', 'sky-railway'],
      routes: [
        { id: 'r1', name: '家庭光纤直连', host: 'https://cinema.home.example:8920', latencyMs: 14, active: true },
        { id: 'r2', name: '外网 IPv6 直连', host: 'https://v6.cinema.example:8920', latencyMs: 36, active: false },
        { id: 'r3', name: '高速备用线路', host: 'https://relay.cinema.example:8443', latencyMs: 52, active: false }
      ]
    },
    {
      id: 'srv-jf',
      name: '海外片库 · Jellyfin',
      protocol: 'Jellyfin',
      color: '#A47DFB',
      endpoint: 'https://media.studio.example',
      routeLabel: '优选高速线路',
      latencyMs: 58,
      onlineSubtitles: true,
      builtin: true,
      libraryCount: 3,
      itemIds: ['desert-eclipse', 'orbital-horizon', 'nordic-fjord', 'sky-railway'],
      routes: [
        { id: 'r1', name: '优选高速线路（跟随系统网络）', host: 'https://media.studio.example', latencyMs: 58, active: true },
        { id: 'r2', name: '亚太直连线路', host: 'https://ap.studio.example', latencyMs: 74, active: false },
        { id: 'r3', name: '边缘加速线路', host: 'https://edge.studio.example', latencyMs: 92, active: false }
      ]
    },
    {
      id: 'srv-plex',
      name: '书房收藏 · Plex',
      protocol: 'Plex',
      color: '#F0AD14',
      endpoint: 'https://plex.home.example:32400',
      routeLabel: '本地直连',
      latencyMs: 19,
      onlineSubtitles: false,
      builtin: true,
      libraryCount: 3,
      itemIds: ['neon-rain', 'shanghai-amber', 'nordic-fjord'],
      routes: [
        { id: 'r1', name: '本地直连（OAuth 已授权）', host: 'https://plex.home.example:32400', latencyMs: 19, active: true },
        { id: 'r2', name: 'Plex Direct 远程访问', host: 'https://remote.plex.example:32400', latencyMs: 46, active: false }
      ]
    },
    {
      id: 'srv-fnos',
      name: '飞牛影视 NAS',
      protocol: 'fnOS',
      color: '#5CA4FF',
      endpoint: 'http://nas.home.example:5666',
      routeLabel: '万兆内网直连',
      latencyMs: 6,
      onlineSubtitles: false,
      builtin: true,
      libraryCount: 2,
      itemIds: ['shanghai-amber', 'sky-railway'],
      routes: [
        { id: 'r1', name: '万兆内网直连', host: 'http://nas.home.example:5666', latencyMs: 6, active: true },
        { id: 'r2', name: 'FN Connect 远程穿透', host: 'https://fn.home.example:5667', latencyMs: 38, active: false }
      ]
    }
  ];

  /* mDNS / Bonjour 局域网自动发现示例（全部采用 RFC 2606 保留域名，零私有 IP） */
  const DISCOVERED_LAN_SERVERS = [
    { id: 'lan-emby', name: '书房 Emby Pro', protocol: 'Emby', url: 'http://emby-study.lan.example:8096', latencyMs: 4, hint: '局域网自动发现 · mDNS' },
    { id: 'lan-jf', name: '影音柜 Jellyfin', protocol: 'Jellyfin', url: 'http://jellyfin-rack.lan.example:8096', latencyMs: 5, hint: '局域网自动发现 · Bonjour' },
    { id: 'lan-fnos', name: '卧室飞牛 NAS', protocol: 'fnOS', url: 'http://fnos-bedroom.lan.example:5666', latencyMs: 3, hint: '局域网自动发现 · 万兆内网' }
  ];

  /* 剪贴板智能粘贴识别演示样本 */
  const CLIPBOARD_PRESETS = [
    'https://theater.north.example:8920  账号: cinema_member  协议: Emby',
    'http://jellyfin-lab.lan.example:8096  user=studio_fan'
  ];

  const CELLULAR_QUALITY_OPTIONS = [
    { id: 'original', label: '原画直出', desc: '不限码率，保持最高画质' },
    { id: '1080p', label: '1080p · 8 Mbps', desc: '清晰均衡，推荐 5G 使用' },
    { id: '720p', label: '720p · 3 Mbps', desc: '省流流畅，适合高铁弱网' }
  ];

  const SLEEP_TIMER_OPTIONS = [
    { id: 'off', label: '关闭', minutes: 0 },
    { id: '15m', label: '15 分钟', minutes: 15 },
    { id: '30m', label: '30 分钟', minutes: 30 },
    { id: '60m', label: '60 分钟', minutes: 60 },
    { id: 'end', label: '播完本集', minutes: -1 }
  ];

  const ASPECT_MODES = [
    { id: 'fit', label: '原始比例', cssFit: 'contain' },
    { id: 'fill', label: '铺满去黑边', cssFit: 'cover' },
    { id: '16-9', label: '16:9 宽银幕', cssFit: 'fill' }
  ];

  const LIBRARIES = [
    { id: 'all', name: '全部片库', icon: 'library' },
    { id: 'movies', name: '电影', icon: 'film' },
    { id: 'series', name: '剧集', icon: 'tv' },
    { id: 'anime', name: '动画', icon: 'spark' },
    { id: 'doc', name: '纪录片', icon: 'globe' }
  ];

  /* 统一秒级进度真源 + 结构化分集模型（全部采用「原画直出」术语） */
  const MEDIA_ITEMS = [
    {
      id: 'orbital-horizon',
      title: '星环纪元',
      originalTitle: 'Orbital Horizon',
      year: 2025,
      rating: 9.2,
      type: 'movie',
      library: 'movies',
      kidSafe: false,
      durationSec: 8880,
      defaultResumeSec: 5508, // 01:31:48
      videoTag: '4K Dolby Vision',
      shortVideoTag: '4K DV',
      audioTag: 'TrueHD 7.1 Atmos',
      codecDetail: 'HEVC Main 10 · 68.4 Mbps · 23.976 fps · BT.2020 PQ',
      genres: ['科幻', '太空歌剧', 'IMAX'],
      director: '林栖舟',
      cast: [
        { name: '陈砚声', role: '领航员 陆沉', initials: '陈' },
        { name: '苏晚宁', role: '轨道物理学家 沈岚', initials: '苏' },
        { name: '周明远', role: '总控指挥官 顾衡', initials: '周' },
        { name: '林知夏', role: '深空通讯官 许清', initials: '林' }
      ],
      overview: '在太阳系外缘环带空间站失联七年后，一支仅由四人组成的深空勘测队穿过引力透镜边界，在金色吸积盘边缘打捞出一份改写人类航行史的声学黑匣子。',
      backdrop: './assets/hero-orbital.jpg',
      poster: './assets/poster-orbital.jpg',
      playerFrame: './assets/player-frame.jpg',
      heroFeatured: true,
      defaultFavorite: true,
      defaultWatched: false,
      introSkipRange: [15, 98],
      outroStartSec: 8610,
      offlineSizeLabel: '6.4 GB',
      sources: [
        { id: 's1', label: '4K Remux · Dolby Vision P8', bitrate: '68.4 Mbps', size: '64.2 GB', format: 'MKV · 原画直出' },
        { id: 's2', label: '4K WEB-DL · HDR10', bitrate: '24.6 Mbps', size: '21.8 GB', format: 'MP4 · 原画直出' },
        { id: 's3', label: '1080p SDR · 移动流畅版', bitrate: '8.2 Mbps', size: '7.4 GB', format: 'MKV · 原画直出' }
      ],
      audioTracks: [
        { id: 'a1', label: '原声 · Dolby TrueHD Atmos 7.1', lang: '国语 / 英语' },
        { id: 'a2', label: '原声兼容 · EAC3 5.1', lang: '国语 / 英语' },
        { id: 'a3', label: '导演评论音轨 · AAC 2.0', lang: '国语' }
      ],
      subtitles: [
        { id: 'sub1', label: '简英双语特效字幕', format: 'ASS · 外挂', recommended: true },
        { id: 'sub2', label: '简体中文官方字幕', format: 'SRT · 内封' },
        { id: 'sub3', label: '繁體中文官方字幕', format: 'PGS · 内封' },
        { id: 'sub0', label: '关闭字幕', format: '无' }
      ]
    },
    {
      id: 'neon-rain',
      title: '雨夜回声',
      originalTitle: 'Echoes in Neon Rain',
      year: 2024,
      rating: 8.8,
      type: 'series',
      library: 'series',
      kidSafe: false,
      durationSec: 3120,
      defaultResumeSec: 1192, // S1E4 00:19:52
      defaultEpisodeId: 'neon-rain-s1e4',
      videoTag: '4K HDR10+',
      shortVideoTag: '4K HDR',
      audioTag: 'DTS-HD MA 5.1',
      codecDetail: 'HEVC Main 10 · 34.2 Mbps · 24.000 fps · BT.2020',
      genres: ['赛博悬疑', '犯罪', '剧集'],
      director: '程默',
      cast: [
        { name: '陆景深', role: '记忆修复师 秦川', initials: '陆' },
        { name: '江清禾', role: '刑侦督察 温昭', initials: '江' },
        { name: '顾时安', role: '档案员 宋澈', initials: '顾' },
        { name: '叶微澜', role: '声纹顾问 唐简', initials: '叶' }
      ],
      overview: '终年阴雨的临海新港出现多起没有物理痕迹的失忆案件。当修复师秦川从一段残破录音中听见自己的声音，霓虹倒影之下的城市记忆网络开始层层崩塌。',
      backdrop: './assets/hero-neon-rain.jpg',
      poster: './assets/poster-neon-rain.jpg',
      playerFrame: './assets/hero-neon-rain.jpg',
      heroFeatured: true,
      defaultFavorite: true,
      defaultWatched: false,
      introSkipRange: [20, 105],
      outroStartSec: 2940,
      offlineSizeLabel: '1.8 GB / 集',
      seasons: [
        {
          season: 1,
          label: '第 1 季',
          episodes: [
            { episodeId: 'neon-rain-s1e1', season: 1, num: 1, title: '失声的雨季', durationSec: 3240, defaultResumeSec: 3240, watched: true, introSkipRange: [18, 102], outroStartSec: 3060, still: './assets/hero-neon-rain.jpg', summary: '新港南区信号塔宕机当晚，三名目击者同时遗忘了同一小时。' },
            { episodeId: 'neon-rain-s1e2', season: 1, num: 2, title: '高架桥下的磁带', durationSec: 3060, defaultResumeSec: 3060, watched: true, introSkipRange: [18, 102], outroStartSec: 2880, still: './assets/hero-orbital.jpg', summary: '秦川在旧电车车库找到编号 07 的模拟磁带。' },
            { episodeId: 'neon-rain-s1e3', season: 1, num: 3, title: '琥珀折射', durationSec: 2940, defaultResumeSec: 2940, watched: true, introSkipRange: [18, 102], outroStartSec: 2760, still: './assets/hero-desert-eclipse.jpg', summary: '温昭发现档案室的访问日志被同一份校验签名改写。' },
            { episodeId: 'neon-rain-s1e4', season: 1, num: 4, title: '回声走廊', durationSec: 3120, defaultResumeSec: 1192, watched: false, introSkipRange: [20, 105], outroStartSec: 2940, still: './assets/hero-neon-rain.jpg', summary: '两人潜入停运的地下中继站，声纹比对指向五年前的旧案。' },
            { episodeId: 'neon-rain-s1e5', season: 1, num: 5, title: '镜面盲区', durationSec: 3300, defaultResumeSec: 0, watched: false, introSkipRange: [20, 105], outroStartSec: 3120, still: './assets/player-frame.jpg', summary: '暴雨升级，全城备用电源切换期间真相浮出水面。' }
          ]
        },
        {
          season: 2,
          label: '第 2 季',
          episodes: [
            { episodeId: 'neon-rain-s2e1', season: 2, num: 1, title: '潮汐重启', durationSec: 3480, defaultResumeSec: 0, watched: false, introSkipRange: [16, 98], outroStartSec: 3300, still: './assets/hero-neon-rain.jpg', summary: '三年后晴朗初至，新的匿名音频再次寄往修复室。' },
            { episodeId: 'neon-rain-s2e2', season: 2, num: 2, title: '无名频段', durationSec: 3180, defaultResumeSec: 0, watched: false, introSkipRange: [16, 98], outroStartSec: 3000, still: './assets/hero-orbital.jpg', summary: '旧港区的广播频道在午夜准时播报坐标。' }
          ]
        }
      ],
      sources: [
        { id: 's1', label: '4K Blu-ray · HDR10+', bitrate: '34.2 Mbps', size: '13.4 GB', format: 'MKV · 原画直出' },
        { id: 's2', label: '1080p Hi10P · 省流版', bitrate: '9.4 Mbps', size: '3.6 GB', format: 'MKV · 原画直出' }
      ],
      audioTracks: [
        { id: 'a1', label: '国语原声 · DTS-HD MA 5.1', lang: '国语' },
        { id: 'a2', label: '国语 · AAC 2.0', lang: '国语' }
      ],
      subtitles: [
        { id: 'sub1', label: '简体中文特效字幕', format: 'ASS · 内封', recommended: true },
        { id: 'sub2', label: '中英双语字幕', format: 'SRT · 外挂' },
        { id: 'sub0', label: '关闭字幕', format: '无' }
      ]
    },
    {
      id: 'desert-eclipse',
      title: '沙海日蚀',
      originalTitle: 'Dune of the Eclipse',
      year: 2025,
      rating: 9.0,
      type: 'movie',
      library: 'movies',
      kidSafe: false,
      durationSec: 9660,
      defaultResumeSec: 1754, // 00:29:14
      videoTag: '4K HDR10',
      shortVideoTag: '4K HDR',
      audioTag: 'Dolby Atmos',
      codecDetail: 'HEVC Main 10 · 54.8 Mbps · 23.976 fps · BT.2020',
      genres: ['史诗', '冒险', '科幻'],
      director: '徐苍梧',
      cast: [
        { name: '沈渡', role: '星图测绘师 纪行', initials: '沈' },
        { name: '白鹭', role: '沙舟领航员 黎明', initials: '白' },
        { name: '裴朔', role: '观测台守望者 贺兰', initials: '裴' }
      ],
      overview: '每逢百年大日蚀，赤金荒漠深处的黑曜巨碑便会露出地平线。测绘师纪行踏上横穿无人沙海的远征，在光影交错的七分钟里解密古老气候引擎。',
      backdrop: './assets/hero-desert-eclipse.jpg',
      poster: './assets/poster-desert.jpg',
      playerFrame: './assets/hero-desert-eclipse.jpg',
      heroFeatured: true,
      defaultFavorite: false,
      defaultWatched: false,
      introSkipRange: [12, 82],
      outroStartSec: 9380,
      offlineSizeLabel: '5.8 GB',
      sources: [
        { id: 's1', label: '4K IMAX Enhanced · HDR10', bitrate: '54.8 Mbps', size: '58.9 GB', format: 'MKV · 原画直出' },
        { id: 's2', label: '1080p Blu-ray · SDR', bitrate: '11.5 Mbps', size: '12.1 GB', format: 'MKV · 原画直出' }
      ],
      audioTracks: [
        { id: 'a1', label: '原声 · Dolby Atmos 7.1', lang: '英语' },
        { id: 'a2', label: '国语配音 · AC3 5.1', lang: '国语' }
      ],
      subtitles: [
        { id: 'sub1', label: '简体中文精校字幕', format: 'ASS · 外挂', recommended: true },
        { id: 'sub2', label: 'English SDH', format: 'SRT · 内封' },
        { id: 'sub0', label: '关闭字幕', format: '无' }
      ]
    },
    {
      id: 'shanghai-amber',
      title: '琥珀华年',
      originalTitle: 'Golden Lanes 1993',
      year: 2024,
      rating: 8.9,
      type: 'series',
      library: 'series',
      kidSafe: false,
      durationSec: 2760,
      defaultResumeSec: 2090, // S1E12 00:34:50
      defaultEpisodeId: 'shanghai-amber-s1e12',
      videoTag: '4K HLG HDR',
      shortVideoTag: '4K HDR',
      audioTag: 'LPCM 5.1',
      codecDetail: 'HEVC Main 10 · 28.0 Mbps · 25.000 fps · HLG',
      genres: ['年代', '剧情', '华语'],
      director: '顾长河',
      cast: [
        { name: '许砚清', role: '商行合伙人 周谨', initials: '许' },
        { name: '林疏影', role: '建筑设计师 沈璧', initials: '林' },
        { name: '方鹤年', role: '老洋房房东 齐伯', initials: '方' }
      ],
      overview: '九十年代初春的申城夜色里，一盏盏老洋房暖金灯火见证着几代手艺人与创业者在时代浪潮中的守望与抉择。',
      backdrop: './assets/poster-shanghai-noir.jpg',
      poster: './assets/poster-shanghai-noir.jpg',
      playerFrame: './assets/hero-neon-rain.jpg',
      heroFeatured: false,
      defaultFavorite: true,
      defaultWatched: false,
      introSkipRange: [10, 95],
      outroStartSec: 2580,
      offlineSizeLabel: '1.5 GB / 集',
      seasons: [
        {
          season: 1,
          label: '第 1 季',
          episodes: [
            { episodeId: 'shanghai-amber-s1e11', season: 1, num: 11, title: '梧桐细雨', durationSec: 2820, defaultResumeSec: 2820, watched: true, introSkipRange: [10, 95], outroStartSec: 2640, still: './assets/poster-shanghai-noir.jpg', summary: '外贸订单突生变数，周谨在雨夜赶赴旧码头谈判。' },
            { episodeId: 'shanghai-amber-s1e12', season: 1, num: 12, title: '霓虹长街', durationSec: 2760, defaultResumeSec: 2090, watched: false, introSkipRange: [10, 95], outroStartSec: 2580, still: './assets/hero-neon-rain.jpg', summary: '老洋房修缮图纸揭晓，尘封十年的契约重见天日。' },
            { episodeId: 'shanghai-amber-s1e13', season: 1, num: 13, title: '春申潮起', durationSec: 2880, defaultResumeSec: 0, watched: false, introSkipRange: [10, 95], outroStartSec: 2700, still: './assets/hero-desert-eclipse.jpg', summary: '新的合伙协议落定，长街灯火彻夜未熄。' }
          ]
        }
      ],
      sources: [
        { id: 's1', label: '4K 臻彩 · HLG HDR', bitrate: '28.0 Mbps', size: '9.2 GB', format: 'MKV · 原画直出' }
      ],
      audioTracks: [
        { id: 'a1', label: '沪语原声 · LPCM 5.1', lang: '沪语' },
        { id: 'a2', label: '普通话 · EAC3 5.1', lang: '国语' }
      ],
      subtitles: [
        { id: 'sub1', label: '简体中文（含方言注释）', format: 'ASS · 内封', recommended: true },
        { id: 'sub0', label: '关闭字幕', format: '无' }
      ]
    },
    {
      id: 'nordic-fjord',
      title: '极夜灯塔',
      originalTitle: 'North of the Fjord',
      year: 2024,
      rating: 8.7,
      type: 'movie',
      library: 'doc',
      kidSafe: true,
      durationSec: 5640,
      defaultResumeSec: 0,
      videoTag: '4K Dolby Vision',
      shortVideoTag: '4K DV',
      audioTag: 'Dolby Atmos',
      codecDetail: 'HEVC Main 10 · 42.5 Mbps · 50.000 fps · BT.2020',
      genres: ['纪录片', '自然', '极地'],
      director: '安德斯·林德',
      cast: [
        { name: '旁白 · 程远', role: '中文解说', initials: '程' },
        { name: '海伦娜·索尔', role: '冰川摄影指导', initials: '海' }
      ],
      overview: '历时三个冬季驻守北大西洋黑色火山海岸，以 8K 大画幅镜头记录极光掠过峡湾、海浪拍击玄武岩悬崖与百年自动灯塔的静谧脉动。',
      backdrop: './assets/poster-nordic-fjord.jpg',
      poster: './assets/poster-nordic-fjord.jpg',
      playerFrame: './assets/poster-nordic-fjord.jpg',
      heroFeatured: false,
      defaultFavorite: false,
      defaultWatched: true,
      introSkipRange: null,
      outroStartSec: 5460,
      offlineSizeLabel: '3.2 GB',
      sources: [
        { id: 's1', label: '4K 50fps · Dolby Vision', bitrate: '42.5 Mbps', size: '29.8 GB', format: 'MKV · 原画直出' }
      ],
      audioTracks: [
        { id: 'a1', label: '原声环境音 · Dolby Atmos', lang: '英语' },
        { id: 'a2', label: '中文解说 · EAC3 5.1', lang: '国语' }
      ],
      subtitles: [
        { id: 'sub1', label: '简体中文字幕', format: 'SRT · 内封', recommended: true },
        { id: 'sub0', label: '关闭字幕', format: '无' }
      ]
    },
    {
      id: 'sky-railway',
      title: '云端电车之夏',
      originalTitle: 'Summer Over the Sea Rail',
      year: 2025,
      rating: 9.1,
      type: 'movie',
      library: 'anime',
      kidSafe: true,
      durationSec: 6720,
      defaultResumeSec: 3024, // 00:50:24
      videoTag: '4K HDR10',
      shortVideoTag: '4K HDR',
      audioTag: 'FLAC 5.1',
      codecDetail: 'HEVC Main 10 · 38.6 Mbps · 23.976 fps · BT.2020',
      genres: ['动画', '奇幻', '治愈'],
      director: '高桥晴海',
      cast: [
        { name: '星野葵', role: '配音 · 晴子', initials: '星' },
        { name: '森田悠真', role: '配音 · 苍太', initials: '森' }
      ],
      overview: '每逢积雨云漫过海平面的傍晚，潮汐退去后的海上高架铁轨便会亮起信号灯。少年苍太登上最后一班暮色电车，只为归还一枚跨越十年的车站纪念章。',
      backdrop: './assets/poster-anime-sky.jpg',
      poster: './assets/poster-anime-sky.jpg',
      playerFrame: './assets/poster-anime-sky.jpg',
      heroFeatured: false,
      defaultFavorite: true,
      defaultWatched: false,
      introSkipRange: [18, 108],
      outroStartSec: 6480,
      offlineSizeLabel: '2.1 GB',
      sources: [
        { id: 's1', label: 'BD Remux · FLAC 5.1 + ASS 特效', bitrate: '38.6 Mbps', size: '31.4 GB', format: 'MKV · 原画直出' },
        { id: 's2', label: '1080p 压制版 · 轻量流畅', bitrate: '7.8 Mbps', size: '6.2 GB', format: 'MKV · 原画直出' }
      ],
      audioTracks: [
        { id: 'a1', label: '日语原声 · FLAC 5.1', lang: '日语' },
        { id: 'a2', label: '国语配音 · AAC 2.0', lang: '国语' }
      ],
      subtitles: [
        { id: 'sub1', label: '繁简特效歌词字幕（libass）', format: 'ASS · 内封', recommended: true },
        { id: 'sub2', label: '简体中文字幕', format: 'SRT · 外挂' },
        { id: 'sub0', label: '关闭字幕', format: '无' }
      ]
    }
  ];

  /* 校验媒体服务器地址（用于原生添加服务器表单与连接测试） */
  function validateServerEndpoint(raw) {
    if (typeof raw !== 'string') {
      return { ok: false, error: '请输入服务器地址，例如 https://cinema.home.example:8920' };
    }
    if (/[\u0000-\u001F\u007F-\u009F]/.test(raw)) {
      return { ok: false, error: '服务器地址不能包含控制字符或换行符' };
    }
    const trimmed = raw.trim();
    if (!trimmed) {
      return { ok: false, error: '服务器地址不能为空' };
    }
    if (/\s/.test(trimmed)) {
      return { ok: false, error: '服务器地址不能包含空格' };
    }
    const hasScheme = trimmed.includes('://');
    const candidate = hasScheme ? trimmed : ('https://' + trimmed);
    let parsed;
    try {
      parsed = new URL(candidate);
    } catch (_) {
      return { ok: false, error: '服务器地址格式无效，请使用 http:// 或 https:// 地址' };
    }
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      return { ok: false, error: '仅支持 http:// 或 https:// 媒体服务器地址' };
    }
    if (!parsed.hostname) {
      return { ok: false, error: '服务器主机名不能为空' };
    }
    if (parsed.username || parsed.password) {
      return { ok: false, error: '请勿将账号密码拼接在地址中，请在下方表单单独填写' };
    }
    const normalized = `${parsed.protocol}//${parsed.host}${parsed.pathname && parsed.pathname !== '/' ? parsed.pathname.replace(/\/+$/, '') : ''}`;
    const host = parsed.hostname.toLowerCase();
    const simulatedUnreachable = /(?:^|\.)(bad|fail|offline|dead|unreachable)(?:\.|$)/i.test(host) || parsed.port === '9999' || parsed.port === '9';
    return { ok: true, normalized, host, protocolScheme: parsed.protocol, simulatedUnreachable };
  }

  /* 从剪贴板文本智能提取服务器地址、协议与用户名 */
  function parseClipboardServerText(raw) {
    const text = String(raw || '').trim();
    if (!text) return { ok: false, error: '剪贴板内容为空' };
    const urlMatch = text.match(/https?:\/\/[^\s"'<>]+/i);
    if (!urlMatch) return { ok: false, error: '未在剪贴板文本中识别到有效 http/https 服务器地址' };
    const ep = validateServerEndpoint(urlMatch[0]);
    if (!ep.ok) return { ok: false, error: ep.error };
    let protocol = 'Emby';
    if (/jellyfin/i.test(text)) protocol = 'Jellyfin';
    else if (/plex/i.test(text) || /:32400\b/.test(ep.normalized)) protocol = 'Plex';
    else if (/fnos|飞牛/i.test(text) || /:5666\b/.test(ep.normalized)) protocol = 'fnOS';
    const userMatch = text.match(/(?:账号|用户名|user(?:name)?)\s*[:=：]\s*([A-Za-z0-9._-]{2,32})/i);
    const username = userMatch ? userMatch[1] : '';
    const hostLabel = ep.host.split('.')[0] || 'media';
    const name = `${hostLabel.toUpperCase()} · ${protocol}`;
    return { ok: true, protocol, url: ep.normalized, username, name };
  }

  /* 校验 Android TV 局域网配服接收端地址（仅用于手机/Mac 反向推送给客厅电视） */
  function validateTvPushEndpoint(raw) {
    if (typeof raw !== 'string' || !raw.trim()) {
      return { ok: false, error: '请输入客厅电视屏幕上显示的局域网配服地址' };
    }
    if (/[\u0000-\u001F\u007F-\u009F]/.test(raw) || /\s/.test(raw.trim())) {
      return { ok: false, error: '电视配服地址不能包含空格或控制字符' };
    }
    const candidate = raw.trim().includes('://') ? raw.trim() : ('http://' + raw.trim());
    let parsed;
    try {
      parsed = new URL(candidate);
    } catch (_) {
      return { ok: false, error: '电视配服地址格式无效，例如 http://tv-living.lan.example:18920' };
    }
    if (parsed.protocol !== 'http:' || !parsed.hostname || !parsed.port) {
      return { ok: false, error: '请填写完整的电视局域网 HTTP 地址与端口（如 http://tv-living.lan.example:18920）' };
    }
    const host = parsed.hostname.toLowerCase();
    const unreachable = /(?:^|\.)(bad|fail|offline|dead|unreachable)(?:\.|$)/i.test(host) || parsed.port === '9999';
    return { ok: true, normalized: `http://${parsed.host}`, unreachable };
  }

  /* 对齐 Rust Core emby-api::normalize_http_proxy_url
   * 注意：移动端与桌面端自身跟随系统网络与分流规则，此函数仅在向客厅 Android TV 推送配置（可选附带 TV 专用代理）时复用
   */
  function normalizeHttpProxyUrl(raw) {
    if (typeof raw !== 'string') {
      return { ok: false, error: '代理地址不能为空' };
    }
    if (/[\u0000-\u001F\u007F-\u009F]/.test(raw)) {
      return { ok: false, error: '代理地址不能包含控制字符或换行符' };
    }
    const trimmed = raw.trim();
    if (!trimmed) {
      return { ok: false, error: '代理地址不能为空' };
    }
    if (/\s/.test(trimmed)) {
      return { ok: false, error: '代理地址不能包含空格或控制字符' };
    }
    if (trimmed.includes('@')) {
      return { ok: false, error: '仅支持无密码 HTTP 代理，暂不支持包含用户名或密码的地址' };
    }
    let withScheme = trimmed;
    const schemeSep = trimmed.indexOf('://');
    if (schemeSep !== -1) {
      const scheme = trimmed.slice(0, schemeSep);
      if (scheme.toLowerCase() !== 'http') {
        return { ok: false, error: '仅支持无密码 HTTP 代理（如 http://proxy.example:7890），暂不支持该协议' };
      }
      withScheme = 'http://' + trimmed.slice(schemeSep + 3);
    } else {
      withScheme = 'http://' + trimmed;
    }

    if (withScheme.includes('?') || withScheme.includes('#')) {
      return { ok: false, error: '代理地址仅允许填写 主机:端口，不要包含路径或查询参数' };
    }

    let parsed;
    try {
      parsed = new URL(withScheme);
    } catch (_) {
      return { ok: false, error: '代理地址格式无效，请使用 http://地址:端口' };
    }

    if (parsed.protocol !== 'http:') {
      return { ok: false, error: '仅支持无密码 HTTP 代理（如 http://proxy.example:7890）' };
    }
    if (parsed.username || parsed.password) {
      return { ok: false, error: '仅支持无密码 HTTP 代理，暂不支持包含用户名或密码的地址' };
    }
    const host = (parsed.hostname || '').trim().toLowerCase();
    if (!host) {
      return { ok: false, error: '代理主机地址不能为空' };
    }
    if (!parsed.port || !/^\d+$/.test(parsed.port)) {
      return { ok: false, error: '请填写有效的显式代理端口（1–65535，且非默认 80 端口），例如 http://proxy.example:7890' };
    }
    const portNum = Number(parsed.port);
    if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
      return { ok: false, error: '请填写有效的代理端口（1–65535）' };
    }
    if (parsed.pathname && parsed.pathname !== '/') {
      return { ok: false, error: '代理地址仅允许填写 主机:端口，不要包含路径或查询参数' };
    }

    const formattedHost = host.includes(':') && !host.startsWith('[') ? `[${host}]` : host;
    const normalized = `http://${formattedHost}:${portNum}`;
    const hostUnreachable = /(?:^|\.)(bad|fail|offline|dead|unreachable)(?:\.|$)/i.test(host);
    const simulatedUnreachable = hostUnreachable || portNum === 9999 || portNum === 9;
    return { ok: true, normalized, host: formattedHost, port: portNum, simulatedUnreachable };
  }

  /* 跨设备加密配置迁移包校验：如检测到 TV 端附带的局域网代理，在移动/桌面端自动剥离以防外出切 5G 断连 */
  const DEMO_MIGRATION_SAMPLE = 'FRAMA-CFG-V1:DEMO-MOCK:eyJzZXJ2ZXJzIjo0LCJwcm9maWxlcyI6MiwicHJveHkiOjF9.v1demo';
  const DEMO_MIGRATION_PASS = '2026';

  function decodeBase64Json(b64) {
    if (!/^[A-Za-z0-9+/]+=*$/.test(b64)) return null;
    try {
      let jsonStr = '';
      if (typeof atob === 'function') {
        jsonStr = atob(b64);
      } else if (typeof Buffer !== 'undefined') {
        jsonStr = Buffer.from(b64, 'base64').toString('utf8');
      } else {
        return null;
      }
      const parsed = JSON.parse(jsonStr);
      return (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) ? parsed : null;
    } catch (_) {
      return null;
    }
  }

  function validateMigrationImport(payload, passphrase) {
    const raw = (payload || '').trim();
    const pass = (passphrase || '').trim();
    if (!raw) {
      return { ok: false, error: '请粘贴 FRAMA-CFG-V1 配置迁移码或导入 .frama 配置文件' };
    }
    if (!raw.startsWith('FRAMA-CFG-V1:DEMO-MOCK:')) {
      return { ok: false, error: '配置包格式无效：本原型仅接受 FRAMA-CFG-V1:DEMO-MOCK:<Base64>.v1demo 脱敏模拟包' };
    }
    const rest = raw.slice('FRAMA-CFG-V1:DEMO-MOCK:'.length);
    const dotIdx = rest.lastIndexOf('.');
    if (dotIdx <= 0 || rest.slice(dotIdx + 1) !== 'v1demo' || /\s/.test(rest)) {
      return { ok: false, error: '配置包签名尾标或结构无效，已拒绝导入' };
    }
    const decoded = decodeBase64Json(rest.slice(0, dotIdx));
    const allowedKeys = ['servers', 'profiles', 'proxy'];
    const hasOnlyAllowedKeys = decoded && Object.keys(decoded).every(k => allowedKeys.includes(k));
    if (!decoded || !hasOnlyAllowedKeys ||
        !Number.isInteger(decoded.servers) || decoded.servers < 1 || decoded.servers > 32 ||
        !Number.isInteger(decoded.profiles) || decoded.profiles < 1 || decoded.profiles > 16 ||
        !Object.prototype.hasOwnProperty.call(decoded, 'proxy') ||
        !Number.isInteger(decoded.proxy) || decoded.proxy < 0 || decoded.proxy > decoded.servers) {
      return { ok: false, error: '配置包载荷 JSON 字段无效或越界（需包含有效 servers / profiles / proxy 整数），已拒绝导入' };
    }
    if (!pass) {
      return { ok: false, error: '请输入导入解包口令（本原型示例口令为 2026）' };
    }
    if (pass !== DEMO_MIGRATION_PASS) {
      return { ok: false, error: '解包口令不匹配（示例口令：2026），原配置保持不变' };
    }
    const ignoredTvProxyNote = decoded.proxy > 0
      ? `；已自动忽略其中 ${decoded.proxy} 条 TV 端局域网代理设置，改用本机系统网络与分流规则（避免外出切 5G 断连）`
      : '';
    return {
      ok: true,
      summary: {
        servers: decoded.servers,
        profiles: decoded.profiles,
        ignoredTvProxies: decoded.proxy,
        note: `原型模拟校验通过：已合并 ${decoded.servers} 台媒体服务器与 ${decoded.profiles} 个空间配置${ignoredTvProxyNote}。`
      }
    };
  }

  function formatTime(sec) {
    const s = Math.max(0, Math.floor(Number(sec) || 0));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const r = s % 60;
    const pad = (n) => String(n).padStart(2, '0');
    return `${pad(h)}:${pad(m)}:${pad(r)}`;
  }

  function formatDurationLabel(sec) {
    const totalMin = Math.max(1, Math.round((Number(sec) || 0) / 60));
    const h = Math.floor(totalMin / 60);
    const m = totalMin % 60;
    if (h > 0 && m > 0) return `${h} 小时 ${m} 分钟`;
    if (h > 0) return `${h} 小时`;
    return `${m} 分钟`;
  }

  function formatRemainingLabel(resumeSec, durationSec, watched) {
    if (watched) return '已看完';
    const r = Math.max(0, Math.floor(Number(resumeSec) || 0));
    const d = Math.max(1, Math.floor(Number(durationSec) || 1));
    if (r <= 0) return '尚未观看';
    if (r >= d) return '已看完';
    const remMin = Math.max(1, Math.ceil((d - r) / 60));
    const h = Math.floor(remMin / 60);
    const m = remMin % 60;
    if (h > 0 && m > 0) return `剩余 ${h} 小时 ${m} 分钟`;
    if (h > 0) return `剩余 ${h} 小时`;
    return `剩余 ${m} 分钟`;
  }

  function formatSpeed(val) {
    const n = Number(val) || 1;
    const fixed = Number.isInteger(n) ? `${n}.0` : String(Number(n.toFixed(2)));
    return `${fixed}x`;
  }

  function formatOffsetLabel(kind, value) {
    const n = Number(value) || 0;
    if (kind === 'audio') {
      if (n === 0) return '0 ms（同步）';
      return n > 0 ? `+${n} ms（声音提前）` : `${n} ms（声音延后）`;
    }
    const fixed = Number(n.toFixed(1));
    if (fixed === 0) return '0.0 s（同步）';
    return fixed > 0 ? `+${fixed.toFixed(1)} s（字幕提前）` : `${fixed.toFixed(1)} s（字幕延后）`;
  }

  function getCastGradient(name) {
    const palettes = [
      'linear-gradient(135deg, #272434 0%, #16151E 100%)',
      'linear-gradient(135deg, #2D2520 0%, #181414 100%)',
      'linear-gradient(135deg, #1E2930 0%, #12171D 100%)',
      'linear-gradient(135deg, #2B212A 0%, #171218 100%)',
      'linear-gradient(135deg, #222923 0%, #131715 100%)'
    ];
    let h = 0;
    const s = String(name || 'F');
    for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) >>> 0;
    return palettes[h % palettes.length];
  }

  function getLatencyTone(ms, reachable) {
    if (reachable === false) return 'error';
    if (ms < 30) return 'good';
    if (ms <= 80) return 'warn';
    return 'error';
  }

  /* 统一 4 格阶梯矢量信号强度条（12x12px，随延迟与异常态自动着色） */
  function renderSignalBarsSvg(ms, offline) {
    if (offline) {
      return '<svg viewBox="0 0 14 14" width="12" height="12" aria-hidden="true" style="width:12px;height:12px;flex-shrink:0;"><rect x="1.5" y="9.5" width="2" height="3" rx="0.6" fill="rgba(255,255,255,0.22)"/><rect x="4.6" y="7" width="2" height="5.5" rx="0.6" fill="rgba(255,255,255,0.22)"/><rect x="7.7" y="4.5" width="2" height="8" rx="0.6" fill="rgba(255,255,255,0.22)"/><rect x="10.8" y="2" width="2" height="10.5" rx="0.6" fill="rgba(255,255,255,0.22)"/><path d="M2 12 12 2" stroke="#FF6B6B" stroke-width="1.6" stroke-linecap="round"/></svg>';
    }
    const n = Number(ms) || 0;
    const activeBars = n < 30 ? 4 : n <= 80 ? 3 : 2;
    const color = activeBars === 4 ? '#4ADE80' : activeBars === 3 ? '#F5C542' : '#FF6B6B';
    const dim = 'rgba(255,255,255,0.18)';
    return `<svg viewBox="0 0 14 14" width="12" height="12" aria-hidden="true" style="width:12px;height:12px;flex-shrink:0;"><rect x="1.5" y="9.5" width="2" height="3" rx="0.6" fill="${activeBars >= 1 ? color : dim}"/><rect x="4.6" y="7" width="2" height="5.5" rx="0.6" fill="${activeBars >= 2 ? color : dim}"/><rect x="7.7" y="4.5" width="2" height="8" rx="0.6" fill="${activeBars >= 3 ? color : dim}"/><rect x="10.8" y="2" width="2" height="10.5" rx="0.6" fill="${activeBars >= 4 ? color : dim}"/></svg>`;
  }

  function flattenEpisodes(item) {
    if (!item || !Array.isArray(item.seasons)) return [];
    const list = [];
    item.seasons.forEach(sn => {
      (sn.episodes || []).forEach(ep => {
        list.push(Object.assign({}, ep, { season: ep.season || sn.season }));
      });
    });
    return list;
  }

  /* 统一运行时状态与强门禁内核（跨端个人空间/儿童模式隔离、动态添加服务器、离线缓存与三级字幕隔离） */
  function createRuntimeEngine() {
    let customServerSeq = 1;
    const profileActiveServer = {};
    PROFILES.forEach(p => { profileActiveServer[p.id] = p.defaultServerId; });

    function normProfileId(profileId) {
      if (profileId === 'living') return 'personal';
      return PROFILES.some(p => p.id === profileId) ? profileId : 'personal';
    }

    // 深拷贝服务器列表（按 profileId 独立维护）
    const serversByProfile = {};
    PROFILES.forEach(p => {
      serversByProfile[p.id] = SERVERS.map(s => ({
        ...s,
        routes: s.routes.map(r => ({ ...r }))
      }));
    });

    // 用户媒体态：key = `${profileId}::${serverId}::${itemId}`
    const itemUserState = {};
    // 分集态：key = `${profileId}::${serverId}::${episodeId}`
    const episodeUserState = {};
    // 外挂/本地字幕会话隔离：key = `${profileId}::${serverId}::${itemId}::${episodeId || 'movie'}::${sourceId || 'default'}`
    const extraSubSessions = {};
    // 按分集 + 片源独立记录已选字幕轨
    const selectedSubByTrackScope = {};
    // 离线缓存状态表（按 profileId 严格隔离，避免儿童模式看到成人离线缓存）
    const downloadsByProfile = {
      personal: {
        'srv-emby::orbital-horizon::movie': {
          serverId: 'srv-emby',
          itemId: 'orbital-horizon',
          episodeId: null,
          status: 'completed',
          progress: 100,
          qualityLabel: '4K SDR 离线版',
          sizeLabel: '6.4 GB',
          cachedAt: '今天 08:20'
        },
        'srv-emby::neon-rain::neon-rain-s1e4': {
          serverId: 'srv-emby',
          itemId: 'neon-rain',
          episodeId: 'neon-rain-s1e4',
          status: 'completed',
          progress: 100,
          qualityLabel: '1080p 离线版',
          sizeLabel: '1.8 GB',
          cachedAt: '昨天 22:15'
        }
      },
      kids: {
        'srv-emby::sky-railway::movie': {
          serverId: 'srv-emby',
          itemId: 'sky-railway',
          episodeId: null,
          status: 'completed',
          progress: 100,
          qualityLabel: '1080p 离线版',
          sizeLabel: '2.1 GB',
          cachedAt: '今天 09:05'
        }
      }
    };

    function subScopeKey(profileId, serverId, itemId, episodeId, sourceId) {
      return `${normProfileId(profileId)}::${serverId}::${itemId}::${episodeId || 'movie'}::${sourceId || 'default'}`;
    }

    function downloadKey(serverId, itemId, episodeId) {
      return `${serverId}::${itemId}::${episodeId || 'movie'}`;
    }

    function getServers(profileId) {
      return serversByProfile[normProfileId(profileId)];
    }

    function getServer(profileId, serverId) {
      const pid = normProfileId(profileId);
      const list = getServers(pid);
      const targetId = serverId || profileActiveServer[pid] || 'srv-emby';
      return list.find(s => s.id === targetId) || list[0];
    }

    function getActiveServerId(profileId) {
      const pid = normProfileId(profileId);
      return profileActiveServer[pid] || 'srv-emby';
    }

    function setActiveServerId(profileId, serverId) {
      const pid = normProfileId(profileId);
      const list = getServers(pid);
      if (list.some(s => s.id === serverId)) {
        profileActiveServer[pid] = serverId;
      }
      return getServer(pid, profileActiveServer[pid]);
    }

    function getProfile(profileId) {
      const pid = normProfileId(profileId);
      return PROFILES.find(p => p.id === pid) || PROFILES[0];
    }

    function testServerConnection(opts) {
      const protocol = (opts && opts.protocol) || 'Emby';
      const check = validateServerEndpoint(opts && opts.url);
      if (!check.ok) return { ok: false, error: check.error };
      if (check.simulatedUnreachable) {
        return { ok: false, error: `无法连接到 ${check.normalized}，请检查服务器地址、端口或当前网络状态` };
      }
      const latencyMs = check.host.includes('.lan.') ? 5 : protocol === 'fnOS' ? 8 : protocol === 'Jellyfin' ? 32 : 18;
      return {
        ok: true,
        normalized: check.normalized,
        latencyMs,
        serverInfo: `${protocol} 媒体服务已响应 · ${latencyMs} ms`
      };
    }

    function addServer(profileId, opts) {
      const pid = normProfileId(profileId);
      const protocol = PROTOCOL_META[opts && opts.protocol] ? opts.protocol : 'Emby';
      const meta = PROTOCOL_META[protocol];
      const check = validateServerEndpoint(opts && opts.url);
      if (!check.ok) return { ok: false, error: check.error };
      if (check.simulatedUnreachable) {
        return { ok: false, error: `连接校验失败：${check.normalized} 暂不可达` };
      }
      const list = getServers(pid);
      const existing = list.find(s => s.endpoint.toLowerCase() === check.normalized.toLowerCase());
      if (existing) {
        profileActiveServer[pid] = existing.id;
        return { ok: true, server: existing, reused: true };
      }
      const rawName = String((opts && opts.name) || '').trim();
      const name = rawName || `${check.host.split('.')[0]} · ${protocol}`;
      const latencyMs = check.host.includes('.lan.') ? 5 : protocol === 'fnOS' ? 7 : 22;
      const routeLabel = check.host.includes('.lan.') ? '局域网直连' : '主线路直连';
      const newSrv = {
        id: `srv-custom-${customServerSeq++}`,
        name,
        protocol,
        color: meta.color,
        endpoint: check.normalized,
        username: String((opts && opts.username) || '').trim() || 'member',
        routeLabel,
        latencyMs,
        onlineSubtitles: meta.onlineSubtitles,
        builtin: false,
        libraryCount: meta.defaultItems.length >= 5 ? 4 : 3,
        itemIds: meta.defaultItems.slice(),
        routes: [
          { id: 'r1', name: routeLabel, host: check.normalized, latencyMs, active: true }
        ]
      };
      list.push(newSrv);
      profileActiveServer[pid] = newSrv.id;
      return { ok: true, server: newSrv, reused: false };
    }

    function removeCustomServer(profileId, serverId) {
      const pid = normProfileId(profileId);
      const list = getServers(pid);
      const idx = list.findIndex(s => s.id === serverId && !s.builtin);
      if (idx === -1) return false;
      list.splice(idx, 1);
      if (profileActiveServer[pid] === serverId) {
        profileActiveServer[pid] = list[0].id;
      }
      return true;
    }

    function getAccessibleItems(profileId, serverId) {
      const pid = normProfileId(profileId);
      const profile = getProfile(pid);
      const srv = getServer(pid, serverId);
      const allowedIds = new Set(srv.itemIds || []);
      return MEDIA_ITEMS.filter(item => {
        if (!allowedIds.has(item.id)) return false;
        if (profile.kidSafe && !item.kidSafe) return false;
        return true;
      });
    }

    /* 强门禁：所有详情、播放、搜索、历史恢复、灵动岛、离线缓存与快捷命令必须经此函数 */
    function getAccessibleItem(profileId, serverId, itemId) {
      if (!itemId) return null;
      return getAccessibleItems(profileId, serverId).find(i => i.id === itemId) || null;
    }

    function getItemState(profileId, serverId, itemId) {
      const pid = normProfileId(profileId);
      const item = MEDIA_ITEMS.find(i => i.id === itemId);
      const key = `${pid}::${serverId}::${itemId}`;
      if (!itemUserState[key] && item) {
        const serverShift = serverId === 'srv-jf' ? -420 : serverId === 'srv-plex' ? 300 : 0;
        const baseResume = item.defaultWatched ? 0 : Math.max(0, Math.min(item.durationSec - 60, (item.defaultResumeSec || 0) + (item.defaultResumeSec > 0 ? serverShift : 0)));
        itemUserState[key] = {
          favorite: Boolean(item.defaultFavorite),
          watched: Boolean(item.defaultWatched),
          resumeSec: baseResume,
          previousResumeSec: null,
          activeEpisodeId: item.defaultEpisodeId || (flattenEpisodes(item)[0] && flattenEpisodes(item)[0].episodeId) || null,
          sourceId: item.sources[0].id,
          audioId: item.audioTracks[0].id,
          subId: item.subtitles[0].id
        };
      }
      return itemUserState[key];
    }

    function getEpisodeState(profileId, serverId, item, episodeId) {
      const pid = normProfileId(profileId);
      const eps = flattenEpisodes(item);
      const ep = eps.find(e => e.episodeId === episodeId) || eps[0];
      if (!ep) return null;
      const key = `${pid}::${serverId}::${ep.episodeId}`;
      if (!episodeUserState[key]) {
        episodeUserState[key] = {
          watched: Boolean(ep.watched),
          resumeSec: ep.watched ? 0 : Math.max(0, Math.min(ep.durationSec - 1, ep.defaultResumeSec || 0)),
          previousResumeSec: null
        };
      }
      return { ep, state: episodeUserState[key] };
    }

    function getItemMetrics(profileId, serverId, item) {
      const pid = normProfileId(profileId);
      const st = getItemState(pid, serverId, item.id);
      if (item.type === 'series') {
        const pair = getEpisodeState(pid, serverId, item, st.activeEpisodeId);
        const ep = pair ? pair.ep : null;
        const est = pair ? pair.state : { watched: st.watched, resumeSec: st.resumeSec };
        const durationSec = ep ? ep.durationSec : item.durationSec;
        const isWatched = Boolean(est.watched);
        const resumeSec = isWatched ? 0 : Math.max(0, Math.min(durationSec - 1, est.resumeSec));
        const pct = isWatched ? 100 : (resumeSec > 0 ? Math.max(1, Math.min(99, Math.round((resumeSec / durationSec) * 100))) : 0);
        const epTag = ep ? `第 ${ep.season} 季 第 ${ep.num} 集` : '';
        const rem = formatRemainingLabel(resumeSec, durationSec, isWatched);
        return {
          favorite: st.favorite,
          watched: isWatched,
          resumeSec,
          durationSec,
          progressPct: pct,
          resumeTime: formatTime(resumeSec),
          progressLabel: ep ? `${epTag} · ${rem}` : rem,
          activeEpisode: ep,
          inContinueWatching: !isWatched && resumeSec > 0
        };
      }
      const durationSec = item.durationSec;
      const resumeSec = st.watched ? 0 : Math.max(0, Math.min(durationSec - 1, st.resumeSec));
      const pct = st.watched ? 100 : (resumeSec > 0 ? Math.max(1, Math.min(99, Math.round((resumeSec / durationSec) * 100))) : 0);
      return {
        favorite: st.favorite,
        watched: st.watched,
        resumeSec,
        durationSec,
        progressPct: pct,
        resumeTime: formatTime(resumeSec),
        progressLabel: formatRemainingLabel(resumeSec, durationSec, st.watched),
        activeEpisode: null,
        inContinueWatching: !st.watched && resumeSec > 0
      };
    }

    function toggleFavorite(profileId, serverId, itemId) {
      const pid = normProfileId(profileId);
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return null;
      const st = getItemState(pid, serverId, item.id);
      st.favorite = !st.favorite;
      return st.favorite;
    }

    function toggleWatched(profileId, serverId, itemId, episodeId) {
      const pid = normProfileId(profileId);
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return null;
      const st = getItemState(pid, serverId, item.id);
      if (item.type === 'series') {
        const targetEpId = episodeId || st.activeEpisodeId;
        const pair = getEpisodeState(pid, serverId, item, targetEpId);
        if (!pair) return false;
        st.activeEpisodeId = pair.ep.episodeId;
        if (!pair.state.watched) {
          pair.state.previousResumeSec = pair.state.resumeSec;
          pair.state.watched = true;
          pair.state.resumeSec = 0;
        } else {
          const restored = pair.state.previousResumeSec !== null ? pair.state.previousResumeSec : 0;
          pair.state.watched = false;
          pair.state.resumeSec = Math.max(0, Math.min(pair.ep.durationSec - 1, restored));
          pair.state.previousResumeSec = null;
        }
        st.watched = pair.state.watched;
        return pair.state.watched;
      }
      if (!st.watched) {
        st.previousResumeSec = st.resumeSec;
        st.watched = true;
        st.resumeSec = 0;
      } else {
        const restored = st.previousResumeSec !== null ? st.previousResumeSec : 0;
        st.watched = false;
        st.resumeSec = Math.max(0, Math.min(item.durationSec - 1, restored));
        st.previousResumeSec = null;
      }
      return st.watched;
    }

    function markEpisodeCompleted(profileId, serverId, itemId, episodeId) {
      const pid = normProfileId(profileId);
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return;
      const st = getItemState(pid, serverId, item.id);
      if (item.type === 'series') {
        const pair = getEpisodeState(pid, serverId, item, episodeId || st.activeEpisodeId);
        if (!pair) return;
        if (!pair.state.watched) {
          pair.state.previousResumeSec = pair.state.resumeSec;
          pair.state.watched = true;
          pair.state.resumeSec = 0;
        }
        if (st.activeEpisodeId === pair.ep.episodeId) st.watched = true;
        return;
      }
      if (!st.watched) {
        st.previousResumeSec = st.resumeSec;
        st.watched = true;
        st.resumeSec = 0;
      }
    }

    function updateProgress(profileId, serverId, itemId, sec, episodeId) {
      const pid = normProfileId(profileId);
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return;
      const st = getItemState(pid, serverId, item.id);
      if (item.type === 'series') {
        const targetEpId = episodeId || st.activeEpisodeId;
        const pair = getEpisodeState(pid, serverId, item, targetEpId);
        if (!pair) return;
        st.activeEpisodeId = pair.ep.episodeId;
        const clamped = Math.max(0, Math.min(pair.ep.durationSec, Math.floor(sec)));
        if (clamped >= pair.ep.durationSec - 15) {
          if (!pair.state.watched) {
            pair.state.previousResumeSec = pair.state.resumeSec;
            pair.state.watched = true;
            pair.state.resumeSec = 0;
          }
          st.watched = true;
        } else {
          pair.state.watched = false;
          pair.state.resumeSec = clamped;
          pair.state.previousResumeSec = null;
          st.watched = false;
        }
        return;
      }
      const clamped = Math.max(0, Math.min(item.durationSec, Math.floor(sec)));
      if (clamped >= item.durationSec - 15) {
        if (!st.watched) {
          st.previousResumeSec = st.resumeSec;
          st.watched = true;
          st.resumeSec = 0;
        }
      } else {
        st.watched = false;
        st.resumeSec = clamped;
        st.previousResumeSec = null;
      }
    }

    function resolvePlaybackTarget(profileId, serverId, itemId, opts) {
      const pid = normProfileId(profileId);
      const options = opts || {};
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return null;
      const st = getItemState(pid, serverId, item.id);
      if (item.type === 'series') {
        const eps = flattenEpisodes(item);
        let ep = null;
        if (options.episodeId) {
          ep = eps.find(e => e.episodeId === options.episodeId) || null;
        } else if (options.season != null && options.num != null) {
          ep = eps.find(e => e.season === Number(options.season) && e.num === Number(options.num)) || null;
        } else if (st.activeEpisodeId) {
          ep = eps.find(e => e.episodeId === st.activeEpisodeId) || null;
        }
        if (!ep) ep = eps[0];
        if (!ep) return null;
        st.activeEpisodeId = ep.episodeId;
        const pair = getEpisodeState(pid, serverId, item, ep.episodeId);
        const startSec = options.startAtIntro && ep.introSkipRange
          ? ep.introSkipRange[0]
          : (options.fromBeginning || pair.state.watched)
            ? 0
            : Math.max(0, Math.min(ep.durationSec - 1, pair.state.resumeSec));
        return {
          item,
          serverId,
          profileId: pid,
          episode: ep,
          episodeId: ep.episodeId,
          title: item.title,
          subtitleLabel: `第 ${ep.season} 季 第 ${ep.num} 集 · ${ep.title}`,
          durationSec: ep.durationSec,
          startSec,
          introSkipRange: ep.introSkipRange || item.introSkipRange || null,
          outroStartSec: ep.outroStartSec || Math.max(0, ep.durationSec - 180),
          frame: ep.still || item.playerFrame
        };
      }
      const startSec = options.startAtIntro && item.introSkipRange
        ? item.introSkipRange[0]
        : (options.fromBeginning || st.watched)
          ? 0
          : Math.max(0, Math.min(item.durationSec - 1, st.resumeSec));
      return {
        item,
        serverId,
        profileId: pid,
        episode: null,
        episodeId: null,
        title: item.title,
        subtitleLabel: `${item.year} · ${item.videoTag}`,
        durationSec: item.durationSec,
        startSec,
        introSkipRange: item.introSkipRange || null,
        outroStartSec: item.outroStartSec || Math.max(0, item.durationSec - 180),
        frame: item.playerFrame
      };
    }

    function getAdjacentEpisode(item, episodeId, delta) {
      const eps = flattenEpisodes(item);
      const idx = eps.findIndex(e => e.episodeId === episodeId);
      if (idx === -1) return null;
      return eps[idx + delta] || null;
    }

    /* 精确片头 / 片尾章节判定：区间外绝不出现跳过片头，永不产生反向跳转或越界 */
    function getChapterSkipState(currentSec, durationSec, introRange, outroStartSec, hasNextEpisode) {
      const cur = Math.max(0, Math.floor(Number(currentSec) || 0));
      const dur = Math.max(1, Math.floor(Number(durationSec) || 1));
      if (Array.isArray(introRange) && introRange.length === 2) {
        const [start, end] = introRange;
        if (cur >= start && cur < end && end < dur) {
          return {
            kind: 'intro',
            label: '跳过片头',
            targetSec: Math.min(end, dur - 1)
          };
        }
      }
      if (outroStartSec && cur >= outroStartSec && cur < dur) {
        if (hasNextEpisode) {
          return {
            kind: 'outro',
            label: '跳过片尾 · 下一集',
            targetSec: dur
          };
        }
        if (cur < dur - 1) {
          return {
            kind: 'outro',
            label: '跳过片尾',
            targetSec: dur
          };
        }
      }
      return null;
    }

    /* 外挂在线字幕 + 本地拖入字幕严格按 profileId + serverId + itemId + episodeId + sourceId 隔离 */
    function getOnlineSubs(profileId, serverId, itemId, episodeId, sourceId) {
      const srv = getServer(profileId, serverId);
      const key = subScopeKey(profileId, serverId, itemId, episodeId, sourceId);
      const list = extraSubSessions[key] || [];
      return list.filter(s => s.isLocal || (srv && srv.onlineSubtitles));
    }

    function mountOnlineSub(profileId, serverId, itemId, subObj, episodeId, sourceId) {
      const srv = getServer(profileId, serverId);
      if (!srv || !srv.onlineSubtitles) return { ok: false, error: `当前 ${srv ? srv.protocol : ''} 协议不支持在线字幕` };
      const key = subScopeKey(profileId, serverId, itemId, episodeId, sourceId);
      if (!extraSubSessions[key]) extraSubSessions[key] = [];
      if (!extraSubSessions[key].some(s => s.id === subObj.id)) {
        extraSubSessions[key].push({ ...subObj, serverId, episodeId: episodeId || null, sourceId: sourceId || null, isOnline: true, isLocal: false });
      }
      selectedSubByTrackScope[key] = subObj.id;
      return { ok: true, sub: subObj };
    }

    function mountLocalSub(profileId, serverId, itemId, subObj, episodeId, sourceId) {
      const key = subScopeKey(profileId, serverId, itemId, episodeId, sourceId);
      if (!extraSubSessions[key]) extraSubSessions[key] = [];
      if (!extraSubSessions[key].some(s => s.id === subObj.id)) {
        extraSubSessions[key].push({ ...subObj, serverId, episodeId: episodeId || null, sourceId: sourceId || null, isOnline: false, isLocal: true });
      }
      selectedSubByTrackScope[key] = subObj.id;
      return { ok: true, sub: subObj };
    }

    function getAllSubtitlesForSession(profileId, serverId, item, episodeId, sourceId) {
      const base = (item && item.subtitles) ? item.subtitles.slice() : [];
      const extras = getOnlineSubs(profileId, serverId, item.id, episodeId, sourceId);
      return extras.concat(base);
    }

    function getSelectedSubId(profileId, serverId, item, episodeId, sourceId) {
      if (!item) return 'sub0';
      const key = subScopeKey(profileId, serverId, item.id, episodeId, sourceId);
      const all = getAllSubtitlesForSession(profileId, serverId, item, episodeId, sourceId);
      const saved = selectedSubByTrackScope[key];
      if (saved && all.some(s => s.id === saved)) return saved;
      const st = getItemState(profileId, serverId, item.id);
      if (st && st.subId && all.some(s => s.id === st.subId)) return st.subId;
      return (item.subtitles && item.subtitles[0] && item.subtitles[0].id) || 'sub0';
    }

    function setSelectedSubId(profileId, serverId, itemId, subId, episodeId, sourceId) {
      const key = subScopeKey(profileId, serverId, itemId, episodeId, sourceId);
      selectedSubByTrackScope[key] = subId;
      const st = getItemState(profileId, serverId, itemId);
      const isExtra = (extraSubSessions[key] || []).some(s => s.id === subId);
      if (st && !isExtra) st.subId = subId;
    }

    /* 离线缓存管理（严格按 profileId 隔离，儿童模式绝不泄漏成人已缓存影片） */
    function getDownloadRecord(profileId, serverId, itemId, episodeId) {
      const pid = normProfileId(profileId);
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return null;
      const map = downloadsByProfile[pid] || {};
      return map[downloadKey(serverId, itemId, episodeId)] || null;
    }

    function startDownload(profileId, serverId, itemId, episodeId, qualityLabel) {
      const pid = normProfileId(profileId);
      const item = getAccessibleItem(pid, serverId, itemId);
      if (!item) return null;
      const map = downloadsByProfile[pid] || (downloadsByProfile[pid] = {});
      const key = downloadKey(serverId, itemId, episodeId);
      if (map[key] && map[key].status === 'completed') return map[key];
      const rec = {
        serverId,
        itemId,
        episodeId: episodeId || null,
        status: 'downloading',
        progress: 24,
        qualityLabel: qualityLabel || '1080p 离线版',
        sizeLabel: item.offlineSizeLabel || '2.4 GB',
        cachedAt: '刚刚'
      };
      map[key] = rec;
      return rec;
    }

    function completeDownload(profileId, serverId, itemId, episodeId) {
      const pid = normProfileId(profileId);
      const map = downloadsByProfile[pid] || {};
      const key = downloadKey(serverId, itemId, episodeId);
      if (!map[key]) return null;
      map[key].status = 'completed';
      map[key].progress = 100;
      map[key].cachedAt = '刚刚完成';
      return map[key];
    }

    function removeDownload(profileId, serverId, itemId, episodeId) {
      const pid = normProfileId(profileId);
      const map = downloadsByProfile[pid] || {};
      const key = downloadKey(serverId, itemId, episodeId);
      if (!map[key]) return false;
      delete map[key];
      return true;
    }

    function listDownloads(profileId) {
      const pid = normProfileId(profileId);
      const map = downloadsByProfile[pid] || {};
      const rows = [];
      Object.values(map).forEach(rec => {
        const item = getAccessibleItem(pid, rec.serverId, rec.itemId);
        if (!item) return;
        let ep = null;
        if (rec.episodeId) {
          ep = flattenEpisodes(item).find(e => e.episodeId === rec.episodeId) || null;
        }
        const srv = getServer(pid, rec.serverId);
        rows.push({ ...rec, item, episode: ep, server: srv });
      });
      return rows;
    }

    function getFilteredItems(profileId, serverId, libraryId, query, filterMode, sortBy) {
      let items = getAccessibleItems(profileId, serverId);
      if (libraryId && libraryId !== 'all') {
        items = items.filter(i => i.library === libraryId);
      }
      if (filterMode === 'unwatched') {
        items = items.filter(i => !getItemMetrics(profileId, serverId, i).watched);
      } else if (filterMode === '4k') {
        items = items.filter(i => i.videoTag.includes('4K'));
      } else if (filterMode === 'favorite') {
        items = items.filter(i => getItemMetrics(profileId, serverId, i).favorite);
      } else if (filterMode === 'continue') {
        items = items.filter(i => getItemMetrics(profileId, serverId, i).inContinueWatching);
      } else if (filterMode === 'offline') {
        const cachedItemIds = new Set(listDownloads(profileId).filter(d => d.serverId === serverId && d.status === 'completed').map(d => d.itemId));
        items = items.filter(i => cachedItemIds.has(i.id));
      }
      if (query && query.trim()) {
        const q = query.trim().toLowerCase();
        items = items.filter(i =>
          i.title.toLowerCase().includes(q) ||
          i.originalTitle.toLowerCase().includes(q) ||
          i.genres.some(g => g.toLowerCase().includes(q)) ||
          i.director.toLowerCase().includes(q)
        );
      }
      if (sortBy === 'year') {
        items = items.slice().sort((a, b) => b.year - a.year || b.rating - a.rating);
      } else if (sortBy === 'title') {
        items = items.slice().sort((a, b) => a.title.localeCompare(b.title, 'zh-Hans-CN'));
      } else {
        items = items.slice().sort((a, b) => b.rating - a.rating || b.year - a.year);
      }
      return items;
    }

    function getLibraryCounts(profileId, serverId) {
      const all = getAccessibleItems(profileId, serverId);
      const counts = { all: all.length, movies: 0, series: 0, anime: 0, doc: 0 };
      all.forEach(i => { if (counts[i.library] != null) counts[i.library]++; });
      return counts;
    }

    return {
      getProfile,
      getServers,
      getServer,
      getActiveServerId,
      setActiveServerId,
      testServerConnection,
      addServer,
      removeCustomServer,
      getAccessibleItems,
      getAccessibleItem,
      getItemState,
      getEpisodeState,
      getItemMetrics,
      toggleFavorite,
      toggleWatched,
      markEpisodeCompleted,
      updateProgress,
      resolvePlaybackTarget,
      getAdjacentEpisode,
      getChapterSkipState,
      getOnlineSubs,
      mountOnlineSub,
      mountLocalSub,
      getAllSubtitlesForSession,
      getSelectedSubId,
      setSelectedSubId,
      getDownloadRecord,
      startDownload,
      completeDownload,
      removeDownload,
      listDownloads,
      getFilteredItems,
      getLibraryCounts
    };
  }

  return {
    VERSION: 'v0.1.1',
    LATEST_VERSION: 'v0.2.0',
    DEMO_MIGRATION_SAMPLE,
    DEMO_MIGRATION_PASS,
    LOGO_SVG: renderLogoSvg('frama-default'),
    renderLogoSvg,
    TV_PAIRING_QR_SVG,
    ICONS,
    PROFILES,
    PROTOCOL_META,
    SERVERS,
    DISCOVERED_LAN_SERVERS,
    CLIPBOARD_PRESETS,
    CELLULAR_QUALITY_OPTIONS,
    SLEEP_TIMER_OPTIONS,
    ASPECT_MODES,
    LIBRARIES,
    MEDIA_ITEMS,
    flattenEpisodes,
    validateServerEndpoint,
    parseClipboardServerText,
    validateTvPushEndpoint,
    normalizeHttpProxyUrl,
    validateMigrationImport,
    formatTime,
    formatDurationLabel,
    formatRemainingLabel,
    formatSpeed,
    formatOffsetLabel,
    getCastGradient,
    getLatencyTone,
    renderSignalBarsSvg,
    createRuntimeEngine
  };
})();
