(() => {
  'use strict';

  const GROUP_MODES = [
    { id: 'group-4', label: '1 Group of 4', slots: [[1, 'Group (4)']] },
    { id: '2x2', label: '2 Groups of 2', slots: [[1, 'Group A (2)'], [2, 'Group B (2)']] },
    { id: '1+3', label: '1 Solo + Group of 3', slots: [[1, 'Solo (1)'], [2, 'Group (3)']] },
    { id: '4-sep', label: '4 Separate Guests', slots: [[1, 'Guest 1'], [2, 'Guest 2'], [3, 'Guest 3'], [4, 'Guest 4']] }
  ];
  const EXP_CATS = ['Sabzi / Groceries', 'Meat / Dairy', 'Cold Drinks / Water', 'Gas / Fuel', 'Staff / Advance', 'Electricity / Rent', 'Cleaning / Supplies', 'Other'];
  const DRINK_PRESETS = ['Cold Drink', 'Mineral Water', 'Soda', 'Masala Cold Drink', 'Lassi', 'Chai', 'Coffee', 'Energy Drink', 'Juice'];

  let state = null;
  let server = null;
  let lastChangeSeq = 0;
  let lastSeenPendingQrIds = new Set();
  let qrChimeTimer = null;
  let activeQrAudioCtx = null;
  let renderedQrDialogKey = '';
  let qrDialogBusy = false;
  // Ask OS notification permission once on first user click (safe no-op if unavailable)
  document.addEventListener('pointerdown', () => {
    try {
      if ('Notification' in window && Notification.permission === 'default') {
        Notification.requestPermission().catch(() => {});
      }
    } catch {}
  }, { once: true });

  function stopQrChime() {
    clearTimeout(qrChimeTimer);
    qrChimeTimer = null;
    if (activeQrAudioCtx) {
      try { activeQrAudioCtx.close(); } catch {}
      activeQrAudioCtx = null;
    }
  }

  function playQrChime() {
    try {
      stopQrChime();
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      const ctx = new AC();
      activeQrAudioCtx = ctx;
      if (ctx.state === 'suspended') ctx.resume().catch(() => {});
      // Long 8-second chime: 10 alternating two-tone bell bursts spaced 0.8s apart
      for (let b = 0; b < 10; b++) {
        const base = ctx.currentTime + b * 0.8;
        [784, 1046.5].forEach((freq, idx) => {
          const osc = ctx.createOscillator();
          const gain = ctx.createGain();
          osc.type = 'triangle';
          osc.frequency.value = freq;
          gain.gain.setValueAtTime(0.001, base + idx * 0.17);
          gain.gain.linearRampToValueAtTime(0.24, base + idx * 0.17 + 0.03);
          gain.gain.exponentialRampToValueAtTime(0.001, base + idx * 0.17 + 0.42);
          osc.connect(gain); gain.connect(ctx.destination);
          osc.start(base + idx * 0.17);
          osc.stop(base + idx * 0.17 + 0.44);
        });
      }
      qrChimeTimer = setTimeout(() => stopQrChime(), 8600);
    } catch {}
  }

  function showDesktopQrNotification(q) {
    try {
      if (!('Notification' in window) || Notification.permission !== 'granted') return;
      const who = [q.customerName, q.customerPhone].filter(Boolean).join(' · ');
      const itemsTxt = (q.items || []).map((it) => `${it.quantity}× ${it.name}`).join(', ');
      new Notification(`New QR Order — ${q.spaceName}`, {
        body: `${who ? who + '\n' : ''}${itemsTxt}\nTotal: ${inr(q.estimatedTotal)}`,
        tag: `bm-qr-${q.id}`,
        requireInteraction: true
      });
    } catch {}
  }

  async function acceptQrFromAlert(qrId, printKot) {
    if (qrDialogBusy) return;
    qrDialogBusy = true;
    stopQrChime();
    try {
      const res = await api(`/api/pos/qr-orders/${qrId}/accept`, {
        method: 'POST',
        body: JSON.stringify({ staffName: staffName || 'Counter', printKot: !!printKot })
      });
      await loadBootstrap(true);
      toast(`Accepted QR order for ${res.order?.spaceName || 'Table'}!`);
    } catch (e) { toast(e.message); }
    finally { qrDialogBusy = false; }
  }

  async function rejectQrFromAlert(qrId) {
    if (qrDialogBusy) return;
    qrDialogBusy = true;
    stopQrChime();
    try {
      await api(`/api/pos/qr-orders/${qrId}/reject`, {
        method: 'POST',
        body: JSON.stringify({ staffName: staffName || 'Counter' })
      });
      await loadBootstrap(true);
      toast('QR order rejected');
    } catch (e) { toast(e.message); }
    finally { qrDialogBusy = false; }
  }

  function renderQrAlerts() {
    const dlg = $('qrOrderDialog');
    const body = $('qrOrderDialogBody');
    if (!dlg || !body) return;
    const pend = (state?.pendingQrOrders || [])
      .filter((q) => q.status === 'pending')
      .sort((a, b) => (Number(a.createdAtMs) || 0) - (Number(b.createdAtMs) || 0)); // FIFO: oldest order first!
    if (!pend.length) {
      renderedQrDialogKey = '';
      stopQrChime();
      if (dlg.open) dlg.close();
      body.innerHTML = '';
      return;
    }

    // Wait until user signs in so we never open behind or obscure the login gate
    if ((!isAdmin && userRole !== 'user') || $('loginDialog')?.open) return;

    const q = pend[0];
    const key = `${q.id}|${pend.length}|${q.updatedAtMs || 0}`;
    if (dlg.open && renderedQrDialogKey === key) return;
    renderedQrDialogKey = key;

    // Require explicit Accept or Reject (block silent Escape dismiss)
    if (!dlg._qrCancelBound) {
      dlg._qrCancelBound = true;
      dlg.addEventListener('cancel', (ev) => ev.preventDefault());
    }

    const items = q.items || [];
    body.innerHTML = `
      <div class="qr-dlg-top">
        <div class="qr-dlg-badge-row">
          <div class="qr-dlg-badge"><span class="qr-dlg-dot"></span>NEW QR ORDER</div>
          ${pend.length > 1 ? `<span class="qr-dlg-count">1 of ${pend.length} waiting</span>` : `<span class="small muted">${elapsed(q.createdAtMs)}</span>`}
        </div>
        <div class="qr-dlg-space">${esc(q.spaceName)}</div>
        <div class="qr-dlg-customer">
          <span>👤 ${esc(q.customerName || 'Guest')}</span>
          ${q.customerPhone ? `<span class="qr-dlg-phone">📞 ${esc(q.customerPhone)}</span>` : ''}
        </div>
      </div>
      <div class="qr-dlg-mid">
        ${items.map((it) => {
          const lineTot = Number(it.unitPrice || 0) * Number(it.quantity || 1);
          const vLbl = it.variantLabel && it.variantLabel !== 'Regular' ? ` · ${it.variantLabel}` : '';
          return `<div class="qr-dlg-item">
            <div style="flex:1;min-width:0">
              <div class="qr-dlg-item-name">${it.quantity}× ${esc(it.name)}</div>
              <div class="qr-dlg-item-sub">${inr(it.unitPrice)} each${esc(vLbl)}${it.note ? ` · ${esc(it.note)}` : ''}</div>
            </div>
            <div class="qr-dlg-item-amt">${inr(lineTot)}</div>
          </div>`;
        }).join('')}
        ${q.note ? `<div class="qr-dlg-note">Note: ${esc(q.note)}</div>` : ''}
        <div class="qr-dlg-total">
          <span class="small muted" style="font-weight:800;letter-spacing:0.6px">${q.paymentStatus === 'paid' ? `PAID ONLINE (${esc((q.paymentProvider || 'online').toUpperCase())})` : (q.spaceId === 'PARCEL' ? 'ORDER TOTAL (PAY AT COUNTER)' : 'ORDER TOTAL (PAY AFTER DINING)')}${q.otpVerified ? ' · OTP ✓' : ''}</span>
          <strong class="serif gold-hi" style="font-size:22px">${inr(q.estimatedTotal)}</strong>
        </div>
      </div>
      <div class="qr-dlg-foot">
        <button type="button" class="btn btn-danger-outline" id="qrdRejBtn">Reject</button>
        <button type="button" class="btn btn-ok" id="qrdAccBtn">Accept</button>
        <button type="button" class="btn btn-gold" id="qrdKotBtn">Accept + KOT</button>
      </div>
    `;
    body.querySelector('#qrdRejBtn').onclick = () => rejectQrFromAlert(q.id);
    body.querySelector('#qrdAccBtn').onclick = () => acceptQrFromAlert(q.id, false);
    body.querySelector('#qrdKotBtn').onclick = () => acceptQrFromAlert(q.id, true);
    if (!dlg.open) dlg.showModal();
  }
  let activeTab = 'floor';
  let userRole = localStorage.getItem('bm_master_role') || ''; // 'admin' | 'user' | ''
  let isAdmin = false;
  let staffName = (localStorage.getItem('bm_master_staff') || '').trim();
  let usingDefaultPass = false;

  // Draft billing state
  const draft = {
    orderId: null,
    tokenNumber: 0,
    status: 'open', // 'open' | 'running' | 'billed'
    paymentStatus: '', // '' | 'paid' | 'cod' (for parcel orders)
    createdAtMs: 0,
    spaceId: '',
    seatSlot: 0,
    seatLabel: '',
    linkedSpaceIds: [],
    items: [],
    custPhone: '',
    custName: '',
    guests: 2,
    discVal: '',
    discType: 'flat',
    applyGst: true
  };

  // UI filters
  let menuSearch = '';
  let menuDiet = 'all';
  let menuCat = 'NONE';
  let billSubTab = 'menu'; // 'menu' | 'running' | 'parcels' | 'tokens'
  let staffMonth = '';
  let staffBasis = 'month';
  let staffAdvFilter = 'all';
  let floorCollapsed = (() => {
    try { return JSON.parse(localStorage.getItem('bm_floor_collapsed') || '{}') || {}; }
    catch { return {}; }
  })();
  let cabinSel = 'C1';
  let cabinDate = '';
  let cabinDur = 60;
  let cabinSlot = '';
  let expDateSel = '';
  let expMonthSel = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit' }).format(new Date());
  let expCatPick = EXP_CATS[0];
  let expModePick = 'Cash';
  let ledDateSel = '';
  let ledYearSel = Number(new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric' }).format(new Date())) || new Date().getFullYear();
  let ledMonthSel = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit' }).format(new Date()).slice(0, 7);
  let ledScope = 'month'; // 'all' | 'month' | 'date'
  let ledMode = 'all';
  let ledStaff = 'all';
  let ledSearch = '';
  let ledAsc = true;
  let settingsMenuSearch = '';
  let lastPreviewPrintJob = null;
  let scannedWifiDevices = null;
  let wifiScanLoading = false;

  // Token composer state
  let tokItems = [];
  let tokSearch = '';
  let tokMode = 'Cash';
  let tokGst = false;
  let tokPhone = '';
  let tokName = '';

  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  const inrFmt = new Intl.NumberFormat('en-IN', { maximumFractionDigits: 2 });
  const inr = (n, forceDec = false) => {
    const v = Number(n) || 0;
    if (forceDec) return '₹' + v.toFixed(2);
    return Math.abs(v % 1) < 0.005 ? '₹' + inrFmt.format(Math.round(v)) : '₹' + v.toFixed(2);
  };
  const round2 = (v) => Math.round((Number(v) || 0) * 100) / 100;
  const isGroupable = (sp) => sp && sp.type === 'table';
  const getModeObj = (spaceId) => {
    const id = state?.tableModes?.[spaceId] || '4-sep';
    return GROUP_MODES.find((m) => m.id === id) || GROUP_MODES[3];
  };

  function istDateIso(ms) {
    return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(ms));
  }
  function istTimeShort(ms) {
    return new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', hour12: true }).format(new Date(ms)).toUpperCase();
  }
  function istDateShort(ms) {
    return new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short', year: '2-digit' }).format(new Date(ms));
  }
  function elapsed(ms) {
    const m = Math.max(0, Math.floor((Date.now() - ms) / 60000));
    return m < 1 ? 'Just now' : m < 60 ? `${m}m` : `${Math.floor(m / 60)}h ${m % 60}m`;
  }
  function lastDays(n) {
    const out = [];
    const now = new Date();
    for (let i = 0; i < n; i++) {
      const d = new Date(now.getTime() - i * 86400000);
      const iso = istDateIso(d.getTime());
      const lbl = i === 0 ? 'Today' : i === 1 ? 'Yesterday' : new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' }).format(d);
      const wd = new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', weekday: 'short' }).format(d);
      out.push({ iso, lbl, wd });
    }
    return out;
  }
  function slotToMin(s) { const [h, m] = (s || '').split(':').map(Number); return Number.isFinite(h) && Number.isFinite(m) ? h * 60 + m : -1; }
  function minToSlot(t) { return `${String(Math.floor(t / 60) % 24).padStart(2, '0')}:${String(t % 60).padStart(2, '0')}`; }
  function fmtSlot12(s) {
    const mins = slotToMin(s); if (mins < 0) return s;
    const h24 = Math.floor(mins / 60) % 24, m = mins % 60, ap = h24 >= 12 ? 'PM' : 'AM';
    return `${((h24 + 11) % 12) + 1}:${String(m).padStart(2, '0')} ${ap}`;
  }
  function allHalfHourSlots() {
    const out = [];
    for (let m = 10 * 60 + 30; m <= 23 * 60; m += 30) out.push(minToSlot(m));
    return out;
  }

  function calcTotals(items, discVal, discType, applyGst) {
    const s = state.settings;
    const subtotal = round2(items.reduce((a, i) => a + Number(i.unitPrice) * Math.max(0, Number(i.quantity)), 0));
    const dv = Math.max(0, Number(discVal) || 0);
    const disc = discType === 'percent' ? round2(subtotal * Math.min(100, dv) / 100) : Math.min(subtotal, round2(dv));
    const taxable = Math.max(0, subtotal - disc);
    const cgst = applyGst ? round2(taxable * Number(s.cgstPercent) / 100) : 0;
    const sgst = applyGst ? round2(taxable * Number(s.sgstPercent) / 100) : 0;
    const raw = taxable + cgst + sgst;
    const grand = s.autoRoundOff ? Math.floor(raw + 0.5) : round2(raw);
    return { subtotal, disc, taxable, cgst, sgst, roundOff: round2(grand - raw), grand };
  }

  function buildUpiUri(amount, note) {
    const upi = (state?.settings?.upiId || '').trim();
    if (!upi.includes('@') || amount <= 0) return null;
    const pn = encodeURIComponent((state.settings.upiPayeeName || state.settings.name || 'My Restaurant').trim());
    const tn = encodeURIComponent((note || 'My Restaurant').slice(0, 40));
    return `upi://pay?pa=${upi}&pn=${pn}&am=${Number(amount).toFixed(2)}&cu=INR&tn=${tn}`;
  }

  let toastTimer = null;
  function toast(msg) {
    const el = $('toast');
    el.textContent = msg;
    el.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.remove('show'), 2800);
  }

  async function api(url, opts = {}) {
    const res = await fetch(url, {
      headers: { 'Content-Type': 'application/json', ...(opts.headers || {}) },
      ...opts
    });
    if (!res.ok) {
      let msg = `HTTP ${res.status}`;
      try { const j = await res.json(); if (j.error) msg = j.error; } catch {}
      throw new Error(msg);
    }
    const ct = res.headers.get('content-type') || '';
    return ct.includes('application/json') ? res.json() : res.text();
  }

  async function loadBootstrap(preserveDraft = true) {
    const data = await api('/api/pos/bootstrap');
    state = data.state;
    server = data.server;
    isAdmin = !!(data.auth && data.auth.isAdmin);
    usingDefaultPass = !!state.settings.usingDefaultAdminPassword;
    if (isAdmin) {
      userRole = 'admin';
      if (data.auth.adminName) staffName = data.auth.adminName;
    } else if (userRole === 'admin') {
      // Admin cookie expired or cleared
      userRole = '';
      localStorage.removeItem('bm_master_role');
    }
    lastChangeSeq = server.changeSeq;
    const pendNow = (state.pendingQrOrders || []).filter((q) => q.status === 'pending');
    const newQrs = pendNow.filter((q) => !lastSeenPendingQrIds.has(q.id));
    if (newQrs.length > 0) {
      playQrChime();
      newQrs.forEach((q) => showDesktopQrNotification(q));
      toast(`New QR order waiting (${pendNow.length})!`);
    }
    lastSeenPendingQrIds = new Set(pendNow.map((q) => q.id));
    if (!cabinDate) cabinDate = state.todayIst;
    if (!expDateSel) expDateSel = state.todayIst;
    if (!staffMonth) staffMonth = (state.todayIst || '2026-12-24').slice(0, 7);
    if (!preserveDraft) draft.applyGst = !!state.settings.gstEnabledByDefault;
    $('defaultPassHint')?.classList.toggle('hidden', !usingDefaultPass);
    updateTopBar();
    renderQrAlerts();
    renderActiveTab();
  }

  function updateTopBar() {
    if (!state || !server) return;
    const wifiLbl = server.wifiSsid ? `${server.wifiSsid} · ` : '';
    const tunnelLive = !!(server.tunnel && server.tunnel.publicUrl);
    $('topSub').textContent = `${isAdmin ? 'ADMIN' : 'USER'} · ${staffName || 'Sign In'} · ${wifiLbl}Sync: ${server.primaryUrl}`;
    const devCount = (server.connectedDevices || []).length;
    $('syncPill').textContent = `⇄ ${devCount} Phone${devCount === 1 ? '' : 's'}${tunnelLive ? ' · 4G' : ''}`;
    const mode = state.settings.printer?.mode || 'usb-raw';
    const pp = $('printerPill');
    pp.textContent = mode === 'usb-raw' ? `⎙ ${state.settings.printer.printerName || 'USB'}`
      : mode === 'serial-com' ? `⎙ ${state.settings.printer.comPort || 'BT'}`
      : mode === 'tcp-9100' ? `⎙ ${state.settings.printer.networkHost || 'LAN'}`
      : '⎙ Preview';
    pp.className = 'pill ' + (mode === 'browser' ? 'pill-warn' : 'pill-ok');
    const sb = $('staffBtn');
    sb.textContent = isAdmin ? `🛡 ${staffName} (Admin)` : staffName ? `👤 ${staffName} (User)` : 'Sign In';
    sb.className = 'pill ' + (isAdmin ? 'pill-gold' : 'pill-info');
    $('loginDeviceLabel').textContent = state.settings.masterDeviceName || `PC Master (${server.machineName})`;
  }

  let authMeta = { adminOtpRequired: false, adminOtpChannels: [], adminOtpMobileMasked: '', adminOtpEmailMasked: '', staffOtpRequired: false, firstMasterLoginDone: false };

  async function refreshAuthMeta() {
    try {
      const st = await api('/api/auth/status');
      authMeta = {
        adminOtpRequired: !!st.adminOtpRequired,
        adminOtpChannels: st.adminOtpChannels || [],
        adminOtpMobileMasked: st.adminOtpMobileMasked || '',
        adminOtpEmailMasked: st.adminOtpEmailMasked || '',
        staffOtpRequired: !!st.staffOtpRequired,
        firstMasterLoginDone: !!st.firstMasterLoginDone
      };
    } catch {}
  }

  async function openLoginGate(focusAdmin = false) {
    await refreshAuthMeta();
    $('userNameInput').value = (!isAdmin && staffName) ? staffName : '';
    $('adminNameInput').value = (isAdmin && staffName) ? staffName : 'Owner';
    $('adminPassInput').value = '';
    if ($('adminOtpInput')) $('adminOtpInput').value = '';
    if ($('staffOtpInput')) $('staffOtpInput').value = '';
    if ($('adminOtpHint')) $('adminOtpHint').textContent = '';
    if ($('staffOtpHint')) $('staffOtpHint').textContent = '';
    $('adminLoginErr').classList.add('hidden');
    $('userLoginErr')?.classList.add('hidden');
    $('defaultPassHint')?.classList.toggle('hidden', !usingDefaultPass);

    const sOtpWrap = $('staffOtpWrap');
    if (sOtpWrap) {
      const sReq = !!authMeta.staffOtpRequired;
      sOtpWrap.classList.toggle('hidden', !sReq);
      sOtpWrap.style.display = sReq ? 'flex' : 'none';
      if ($('userRoleTag')) $('userRoleTag').textContent = sReq ? 'USER LOGIN · STAFF OTP' : 'USER LOGIN · STAFF';
    }

    const otpReq = !!authMeta.adminOtpRequired;
    const otpWrap = $('adminOtpWrap');
    if (otpWrap) {
      otpWrap.classList.toggle('hidden', !otpReq);
      otpWrap.style.display = otpReq ? 'flex' : 'none';
      const chSel = $('adminOtpChannel');
      if (chSel && otpReq) {
        const opts = authMeta.adminOtpChannels.length ? authMeta.adminOtpChannels : ['mobile', 'email', 'totp'];
        chSel.innerHTML = opts.map((c) => {
          const lbl = c === 'email' ? `Email (${authMeta.adminOtpEmailMasked || 'configured'})`
            : c === 'mobile' ? `Mobile SMS (${authMeta.adminOtpMobileMasked || 'configured'})`
            : 'Authenticator App (TOTP)';
          return `<option value="${esc(c)}">${esc(lbl)}</option>`;
        }).join('');
        const syncSendVis = () => { if ($('adminSendOtpBtn')) $('adminSendOtpBtn').style.display = chSel.value === 'totp' ? 'none' : ''; };
        chSel.onchange = syncSendVis;
        syncSendVis();
      }
    }
    if (!$('loginDialog').open) $('loginDialog').showModal();
    if (focusAdmin) setTimeout(() => $('adminPassInput').focus(), 60);
  }

  function switchTab(tab) {
    activeTab = tab;
    document.querySelectorAll('.tab').forEach((b) => {
      const on = b.dataset.tab === tab;
      b.classList.toggle('active', on);
      b.setAttribute('aria-selected', on ? 'true' : 'false');
    });
    document.querySelectorAll('.panel').forEach((p) => p.classList.toggle('active', p.id === `tab-${tab}`));
    renderActiveTab();
    if (tab === 'bill' && billSubTab === 'menu' && !draft.spaceId && !draft.orderId && !draft.items.length) {
      openBillAreaPicker();
    }
  }

  function renderActiveTab() {
    if (!state) return;
    if (activeTab === 'floor') renderFloor();
    else if (activeTab === 'bill') renderBilling();
    else if (activeTab === 'cabins') renderCabins();
    else if (activeTab === 'expense') renderExpenses();
    else if (activeTab === 'staff') renderStaffAttendance();
    else if (activeTab === 'ledger') renderLedger();
    else if (activeTab === 'sync') renderSyncAndSettings();
  }

  // ==================== FLOOR ====================
  function renderFloor() {
    const today = state.todayIst;
    const todayBills = state.bills.filter((b) => b.status === 'paid' && istDateIso(b.settledAtMs) === today);
    const sales = todayBills.reduce((a, b) => a + b.grandTotal, 0);
    const cash = todayBills.reduce((a, b) => a + (b.paymentMode === 'Split' ? b.cashPaid : b.paymentMode === 'Cash' ? b.grandTotal : 0), 0);
    const upi = todayBills.reduce((a, b) => a + (b.paymentMode === 'Split' ? b.upiPaid : b.paymentMode === 'UPI' ? b.grandTotal : 0), 0);
    const todayExp = state.expenses.filter((e) => e.dateIso === today).reduce((a, e) => a + e.amount, 0);
    const openOrders = [...state.activeOrders].sort((a, b) => b.updatedAtMs - a.updatedAtMs);
    const runningOrders = openOrders.filter((o) => o.status === 'running');
    const runningTotal = openOrders.reduce((a, o) => a + calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand, 0);
    const todayTokens = todayBills.filter((b) => b.orderType === 'token').slice(0, 8);
    const devCount = (server.connectedDevices || []).length;

    const cabins = state.spaces.filter((s) => s.type === 'cabin');
    const tables = state.spaces.filter((s) => s.type === 'table');
    const outdoor = state.spaces.filter((s) => s.type === 'outdoor');
    const parcels = state.activeOrders.filter((o) => o.orderType === 'parcel');

    const findMerged = (sid) => state.activeOrders.find((o) => (o.linkedSpaceIds || []).includes(sid));
    const statusLabelHtml = (st) => {
      if (st === 'running') return `<span class="run-dot"></span><strong style="color:#ffba75">(Running)</strong>`;
      if (st === 'billed') return `<strong class="gold">BILLED</strong>`;
      return `<strong class="muted">OPEN</strong>`;
    };
    const renderRunRow = (o, seatName, extraCls = '') => {
      const ot = calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand;
      const qty = o.items.reduce((a, i) => a + i.quantity, 0);
      const unsent = o.items.reduce((a, i) => a + Math.max(0, i.quantity - (i.sentToKitchenQty || 0)), 0);
      const cls = extraCls || (o.status === 'running' ? '' : o.status === 'billed' ? 'st-billed' : 'st-open');
      return `<button type="button" class="tile-run-row ${cls}" data-open-order="${esc(o.id)}" title="Tap to add items or settle">
        <span class="tile-run-left">
          <span class="tile-run-seat">${esc(seatName)}</span>
          <span class="tile-run-meta">${statusLabelHtml(o.status)} · ${qty} item${qty === 1 ? '' : 's'} · ${elapsed(o.createdAtMs)}${unsent > 0 ? ` · <span class="warn">${unsent} new</span>` : ''}</span>
        </span>
        <span class="tile-run-amt">${inr(ot)}</span>
      </button>`;
    };

    const renderGroupableTile = (sp) => {
      const merged = findMerged(sp.id);
      const orders = state.activeOrders.filter((o) => o.spaceId === sp.id && !(o.linkedSpaceIds || []).length).sort((a, b) => a.seatSlot - b.seatSlot);
      const mode = getModeObj(sp.id);
      const count = orders.length;
      const hasRunning = (merged && merged.status === 'running') || orders.some((o) => o.status === 'running');
      const tot = merged
        ? calcTotals(merged.items, merged.discountValue, merged.discountType, merged.applyGst).grand
        : orders.reduce((a, o) => a + calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand, 0);
      const cls = merged ? 'merged' : hasRunning ? 'running' : count >= mode.slots.length && count > 0 ? 'full' : count > 0 ? 'busy' : '';
      const badge = merged
        ? `<span class="badge badge-merged">${merged.status === 'running' ? '● RUN · MERGED' : 'MERGED'}</span>`
        : hasRunning
          ? `<span class="badge badge-running"><span class="run-dot"></span>RUNNING ${count}/${mode.slots.length}</span>`
          : `<span class="badge ${count === 0 ? 'badge-free' : 'badge-open'}">${count} / ${mode.slots.length}</span>`;

      let topBody = '';
      let belowBar = '';
      if (merged) {
        topBody = `<div class="tile-amt info">${inr(tot)}</div><div class="tile-sub">${esc(merged.spaceName)}</div>`;
        belowBar = renderRunRow(merged, `Big Group (#${merged.tokenNumber})`, 'st-merged');
      } else if (count === 0) {
        topBody = `<div class="tile-sub" style="color:var(--text-2);font-weight:600">${esc(mode.label)}</div>`;
        belowBar = `<div class="tile-running-empty"><span>No running bill</span><span class="gold">Tap to start</span></div>`;
      } else {
        topBody = `<div class="tile-amt">${inr(tot)}</div>`;
        belowBar = orders.map((o) => {
          const seatTitle = `${o.seatLabel || `Seat ${o.seatSlot}`}${o.customerName ? ` · ${o.customerName}` : ''}`;
          return renderRunRow(o, seatTitle);
        }).join('');
      }
      return `<div class="space-card-wrap ${cls}">
        <button class="space-tile" data-space-tap="${esc(sp.id)}"><div class="tile-head"><span class="tile-code">${esc(sp.code)}</span>${badge}</div><div class="tile-name">${esc(sp.name)}</div>${topBody}</button>
        <div class="tile-running-strip">${belowBar}</div>
      </div>`;
    };

    const pendQr = (state.pendingQrOrders || []).filter((q) => q.status === 'pending');
    const html = `
      ${pendQr.length ? `
        <div class="card" style="border-color:var(--ok);background:rgba(52,195,143,0.1);margin-bottom:10px">
          <div class="split-line" style="margin-bottom:8px">
            <div class="serif ok" style="font-size:18px">Incoming QR Table Orders (${pendQr.length} waiting)</div>
            <span class="small muted">Confirm before cooking · Pay after dining</span>
          </div>
          <div class="stack" style="gap:8px">
            ${pendQr.map((q) => `
              <div class="info-strip" style="flex-wrap:wrap;gap:10px;align-items:center;border-color:var(--ok)">
                <div style="flex:1;min-width:220px">
                  <div><strong class="gold-hi">${esc(q.spaceName)}</strong>${q.customerName ? ` · ${esc(q.customerName)}` : ''}${q.customerPhone ? ` · <span class="info">${esc(q.customerPhone)}</span>` : ''} <span class="small muted">· ${elapsed(q.createdAtMs)}</span></div>
                  <div class="small" style="margin-top:2px">${(q.items || []).map((it) => `${it.quantity}× ${esc(it.name)}${it.variantLabel && it.variantLabel !== 'Regular' ? ` (${esc(it.variantLabel)})` : ''}`).join(', ')}</div>
                  ${q.note ? `<div class="small warn">Note: ${esc(q.note)}</div>` : ''}
                </div>
                <strong class="serif gold-hi" style="font-size:18px">${inr(q.estimatedTotal)}</strong>
                <div style="display:flex;gap:6px;flex-wrap:wrap">
                  <button class="btn btn-ok btn-sm" data-qr-acc="${esc(q.id)}" data-kot="0">Accept</button>
                  <button class="btn btn-gold btn-sm" data-qr-acc="${esc(q.id)}" data-kot="1">Accept + KOT</button>
                  <button class="btn btn-danger-outline btn-sm" data-qr-rej="${esc(q.id)}">Reject</button>
                </div>
              </div>
            `).join('')}
          </div>
        </div>
      ` : ''}
      <div class="kpi-row">
        <div class="kpi"><div class="k-lbl">Today Sales</div><div class="k-val">${inr(sales)}</div><div class="k-sub">${todayBills.length} bills · Cash ${inr(cash)} / UPI ${inr(upi)}</div></div>
        <div class="kpi"><div class="k-lbl">Running Bills</div><div class="k-val" style="color:#ffba75">${openOrders.length} <span style="font-size:15px">(${inr(runningTotal)})</span></div><div class="k-sub">${runningOrders.length} actively serving · Live sync</div></div>
        <div class="kpi"><div class="k-lbl">Today Expenses</div><div class="k-val warn">${inr(todayExp)}</div><div class="k-sub">Net: ${inr(sales - todayExp)}</div></div>
        <div class="kpi" style="cursor:pointer" id="kpiSyncCard"><div class="k-lbl">Wi-Fi Master Host</div><div class="k-val info" style="font-size:17px">${esc(server.primaryUrl.replace('http://', ''))}</div><div class="k-sub">${devCount} phone(s) synced · ${server.totalSyncRequests} hits</div></div>
      </div>

      <div class="floor-quick-actions">
        <button class="btn btn-running floor-qa-btn" id="floorNewRunningBtn">● + Running Order</button>
        <button class="btn btn-warn floor-qa-btn" id="floorNewTokenBtn">+ New Token</button>
        <button class="btn btn-gold floor-qa-btn" id="floorNewParcelBtn">+ New Parcel</button>
      </div>

      ${openOrders.length ? `
        <div class="section-label"><span>Running &amp; Open Bills (${openOrders.length} active — tap to add items or settle)</span></div>
        <div class="open-strip">${openOrders.map((o) => {
          const t = calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand;
          const isRun = o.status === 'running';
          const iq = o.items.reduce((a, i) => a + i.quantity, 0);
          return `<button class="open-chip ${(o.linkedSpaceIds || []).length >= 2 ? 'merged' : ''}" style="${isRun ? 'border-color:#ff9c42' : ''}" data-open-order="${esc(o.id)}">
            <div class="oc-top" style="display:flex;align-items:center;justify-content:space-between;gap:6px"><span>${esc(o.spaceName)}</span>${isRun ? `<span class="badge badge-running" style="font-size:8.5px;padding:1px 5px"><span class="run-dot"></span>RUN</span>` : `<span class="badge badge-${esc(o.status)}" style="font-size:8.5px;padding:1px 5px">${esc(o.status)}</span>`}</div>
            <div class="oc-amt">${inr(t)}</div>
            <div class="oc-sub">${iq} ${iq === 1 ? 'item' : 'items'} · ${elapsed(o.createdAtMs)} · ${esc(o.staffName || 'Staff')}</div>
          </button>`;
        }).join('')}</div>
      ` : ''}

      ${(() => {
        const tblActive = tables.filter((t) => state.activeOrders.some((o) => o.spaceId === t.id || (o.linkedSpaceIds || []).includes(t.id))).length;
        const cabActive = cabins.filter((c) => state.activeOrders.some((o) => o.spaceId === c.id)).length;
        const outActive = outdoor.filter((o) => state.activeOrders.some((x) => x.spaceId === o.id)).length;
        const mkHdr = (key, title, occ, total) => {
          const closed = !!floorCollapsed[key];
          return `<button type="button" class="section-collapse-hdr ${closed ? 'collapsed' : ''}" data-floor-toggle="${key}">
            <span class="sch-title"><span class="sch-chev">${closed ? '▸' : '▾'}</span>${title}</span>
            <span class="badge ${occ > 0 ? 'badge-running' : 'badge-free'}">${occ > 0 ? `${occ}/${total} ACTIVE` : `${total} FREE`}</span>
          </button>`;
        };
        const tablesHtml = mkHdr('table', 'Shared Indoor Tables (Table 1 – 4 · All Groupings &amp; Merge)', tblActive, tables.length) +
          (floorCollapsed.table ? '' : `<div class="spaces-grid">${tables.map(renderGroupableTile).join('')}</div>`);
        const cabinsHtml = mkHdr('cabin', `Private Cabins (₹${Number(state.settings.cabinHourlyRate).toFixed(0)}/hr)`, cabActive, cabins.length) +
          (floorCollapsed.cabin ? '' : `<div class="spaces-grid cabins">${cabins.map((sp) => {
            const ord = state.activeOrders.find((o) => o.spaceId === sp.id);
            const tot = ord ? calcTotals(ord.items, ord.discountValue, ord.discountType, ord.applyGst).grand : 0;
            const isRun = ord && ord.status === 'running';
            const badge = !ord ? `<span class="badge badge-free">free</span>`
              : isRun ? `<span class="badge badge-running"><span class="run-dot"></span>RUNNING</span>`
              : `<span class="badge badge-${esc(ord.status)}">${esc(ord.status)}</span>`;
            const below = ord
              ? renderRunRow(ord, `${sp.name}${ord.customerName ? ` · ${ord.customerName}` : ` · #${ord.tokenNumber}`}`)
              : `<div class="tile-running-empty"><span>No running bill</span><span class="gold">₹${Number(state.settings.cabinHourlyRate).toFixed(0)}/hr · Free</span></div>`;
            return `<div class="space-card-wrap cabin ${isRun ? 'running' : ord ? 'busy' : ''}">
              <button class="space-tile" data-space-tap="${esc(sp.id)}">
                <div class="tile-head"><span class="tile-code">${esc(sp.code)}</span>${badge}</div>
                <div class="tile-name">${esc(sp.name)}</div>
                ${ord ? `<div class="tile-amt">${inr(tot)}</div>` : `<div class="tile-sub" style="color:var(--muted)">Tap to bill or start running bill</div>`}
              </button>
              <div class="tile-running-strip">${below}</div>
            </div>`;
          }).join('')}</div>`);
        const outdoorHtml = mkHdr('outdoor', 'Outdoor Seating (Outdoor 1 – 5 · Direct Bill)', outActive, outdoor.length) +
          (floorCollapsed.outdoor ? '' : `<div class="spaces-grid">${outdoor.map((sp) => {
            const ord = state.activeOrders.find((o) => o.spaceId === sp.id);
            const tot = ord ? calcTotals(ord.items, ord.discountValue, ord.discountType, ord.applyGst).grand : 0;
            const isRun = ord && ord.status === 'running';
            const badge = !ord ? `<span class="badge badge-free">free</span>`
              : isRun ? `<span class="badge badge-running"><span class="run-dot"></span>RUNNING</span>`
              : `<span class="badge badge-${esc(ord.status)}">${esc(ord.status)}</span>`;
            const below = ord
              ? renderRunRow(ord, `${sp.name}${ord.customerName ? ` · ${ord.customerName}` : ` · #${ord.tokenNumber}`}`)
              : `<div class="tile-running-empty"><span>No running bill</span><span class="gold">Tap to start</span></div>`;
            return `<div class="space-card-wrap ${isRun ? 'running' : ord ? 'busy' : ''}">
              <button class="space-tile" data-space-tap="${esc(sp.id)}">
                <div class="tile-head"><span class="tile-code">${esc(sp.code)}</span>${badge}</div>
                <div class="tile-name">${esc(sp.name)}</div>
                ${ord ? `<div class="tile-amt">${inr(tot)}</div>` : `<div class="tile-sub" style="color:var(--muted)">Walk-in · Tap to bill</div>`}
              </button>
              <div class="tile-running-strip">${below}</div>
            </div>`;
          }).join('')}</div>`);
        return tablesHtml + cabinsHtml + outdoorHtml;
      })()}

      ${(todayTokens.length || parcels.length) ? `<div class="section-label"><span>Today's Prepaid Tokens &amp; Active Parcels</span></div>` : ''}
      ${todayTokens.length ? `<div class="token-strip">${todayTokens.map((tk) => `
        <button class="token-card" data-reprint-token="${esc(tk.id)}">
          <div class="small warn" style="font-weight:700">TOKEN #${tk.tokenNumber} · PREPAID</div>
          <div class="serif gold-hi" style="font-size:17px">${inr(tk.grandTotal)}</div>
          <div class="tile-sub">${esc(tk.customerPhone || tk.customerName || istTimeShort(tk.settledAtMs))}</div>
        </button>`).join('')}</div>` : ''}
      ${parcels.length ? `<div class="spaces-grid">${parcels.map((o) => {
        const t = calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand;
        const ps = o.paymentStatus === 'paid' ? 'paid' : 'cod';
        const pBadge = ps === 'paid'
          ? `<span class="badge badge-free">✓ PAID PARCEL</span>`
          : `<span class="badge badge-warn">PAY ON DELIVERY</span>`;
        const pCust = [o.customerName, o.customerPhone].filter(Boolean).join(' · ');
        return `<button class="space-tile busy" data-open-order="${esc(o.id)}"><div class="tile-head"><span class="tile-code">PARCEL #${o.tokenNumber}</span>${pBadge}</div><div class="tile-name">${esc(o.customerName || `Parcel #${o.tokenNumber}`)}</div><div class="tile-amt">${inr(t)}</div><div class="tile-sub">${pCust ? `${esc(pCust)} · ` : ''}${o.items.reduce((a, i) => a + i.quantity, 0)} items · ${elapsed(o.createdAtMs)}</div></button>`;
      }).join('')}</div>` : ''}
    `;

    const root = $('tab-floor');
    root.innerHTML = html;
    root.querySelectorAll('[data-floor-toggle]').forEach((b) => b.addEventListener('click', () => {
      const k = b.dataset.floorToggle;
      floorCollapsed[k] = !floorCollapsed[k];
      try { localStorage.setItem('bm_floor_collapsed', JSON.stringify(floorCollapsed)); } catch {}
      renderFloor();
    }));
    root.querySelector('#kpiSyncCard')?.addEventListener('click', () => switchTab('sync'));
    root.querySelectorAll('[data-qr-acc]').forEach((b) => b.onclick = () => acceptQrFromAlert(b.dataset.qrAcc, b.dataset.kot === '1'));
    root.querySelectorAll('[data-qr-rej]').forEach((b) => b.onclick = () => rejectQrFromAlert(b.dataset.qrRej));
    root.querySelector('#floorNewRunningBtn')?.addEventListener('click', openRunningPicker);
    root.querySelector('#floorNewTokenBtn')?.addEventListener('click', openTokenComposer);
    root.querySelector('#floorNewParcelBtn')?.addEventListener('click', () => openSpace('PARCEL', 0, ''));
    root.querySelectorAll('[data-open-order]').forEach((b) => b.addEventListener('click', () => {
      const ord = state.activeOrders.find((x) => x.id === b.dataset.openOrder);
      if (ord) openOrder(ord);
    }));
    root.querySelectorAll('[data-reprint-token]').forEach((b) => b.addEventListener('click', () => previewJob('token', b.dataset.reprintToken)));
    root.querySelectorAll('[data-space-tap]').forEach((b) => b.addEventListener('click', () => {
      const sp = state.spaces.find((x) => x.id === b.dataset.spaceTap);
      if (!sp) return;
      const merged = findMerged(sp.id);
      if (merged) { openOrder(merged); return; }
      if (isGroupable(sp)) openTableDialog(sp.id);
      else openSpace(sp.id, 0, '');
    }));
  }

  // ==================== QUICK RUNNING ORDER PICKER ====================
  function openRunningPicker() {
    const body = $('runningPickBody');
    body.innerHTML = `
      <div class="dlg-head"><h3 class="serif" style="color:#ffca8a">Start / Add Running Order</h3><button type="button" class="xbtn" data-close="runningPickDialog">✕</button></div>
      <div class="small muted">Pick any Cabin, Indoor Table, Outdoor Table, or Parcel to start or update a <strong>(Running)</strong> bill:</div>
      <div class="stack" style="max-height:380px;overflow-y:auto;gap:6px">
        ${state.spaces.map((sp) => {
          const activeCnt = state.activeOrders.filter((o) => o.spaceId === sp.id || (o.linkedSpaceIds || []).includes(sp.id)).length;
          return `<button class="seat-row ${activeCnt > 0 ? 'busy' : ''}" style="${activeCnt > 0 ? 'border-color:#ff9c42' : ''}" data-rp-sid="${esc(sp.id)}">
            <div><strong>${esc(sp.name)}</strong> <span class="small muted">· ${esc(sp.type)}</span></div>
            <span class="small" style="font-weight:700;color:${activeCnt > 0 ? '#ffba75' : 'var(--gold)'}">${activeCnt > 0 ? `● ${activeCnt} active` : '+ Start'}</span>
          </button>`;
        }).join('')}
      </div>
      <div class="dlg-foot"><button class="btn" data-close="runningPickDialog">Close</button></div>
    `;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelectorAll('[data-rp-sid]').forEach((b) => b.onclick = () => {
      const sp = state.spaces.find((x) => x.id === b.dataset.rpSid);
      $('runningPickDialog').close();
      if (!sp) return;
      const merged = state.activeOrders.find((o) => (o.linkedSpaceIds || []).includes(sp.id));
      if (merged) { openOrder(merged); return; }
      if (isGroupable(sp)) openTableDialog(sp.id);
      else openSpace(sp.id, 0, '');
    });
    $('runningPickDialog').showModal();
  }

  // ==================== SHARED TABLE DIALOG (ALL 9 TABLES, 4 MODES + MERGE) ====================
  function openTableDialog(spaceId, showMergeTab = false, mergeSel = [spaceId], gName = '') {
    const sp = state.spaces.find((s) => s.id === spaceId);
    if (!sp) return;
    const mode = getModeObj(spaceId);
    const tableOrders = state.activeOrders.filter((o) => o.spaceId === spaceId && !(o.linkedSpaceIds || []).length);
    const allGroupTables = state.spaces.filter(isGroupable);
    const selectedSet = new Set(mergeSel);

    const body = $('tableDialogBody');
    body.innerHTML = `
      <div class="dlg-head"><h3 class="serif gold">${esc(sp.name)} — Seating Mode</h3><button type="button" class="xbtn" data-close="tableDialog">✕</button></div>
      <div class="row-2">
        <button class="btn ${!showMergeTab ? 'btn-gold' : ''}" id="tdSplitTab">Split / Group (4)</button>
        <button class="btn ${showMergeTab ? 'btn-info' : ''}" id="tdMergeTab">Merge 2+ Tables</button>
      </div>
      ${!showMergeTab ? `
        <div class="small muted">CHOOSE GROUPING FOR ${esc(sp.name.toUpperCase())} (INDEPENDENT PER TABLE)</div>
        <div class="mode-grid">${GROUP_MODES.map((m) => `<button class="mode-btn ${m.id === mode.id ? 'active' : ''}" data-pick-mode="${m.id}">${esc(m.label)}</button>`).join('')}</div>
        <div class="stack">${mode.slots.map(([slotNum, slotLabel]) => {
          const ord = tableOrders.find((o) => o.seatSlot === slotNum);
          const lbl = (ord && ord.seatLabel) ? ord.seatLabel : slotLabel;
          const tot = ord ? calcTotals(ord.items, ord.discountValue, ord.discountType, ord.applyGst).grand : 0;
          const stBadge = !ord ? '' : ord.status === 'running'
            ? `<span class="badge badge-running" style="margin-right:6px"><span class="run-dot"></span>RUNNING BILL</span>`
            : `<span class="badge badge-${esc(ord.status)}" style="margin-right:6px">${esc(ord.status)}</span>`;
          return `<button class="seat-row ${ord ? 'busy' : ''}" style="${ord?.status === 'running' ? 'border-color:#ff9c42' : ''}" data-pick-slot="${slotNum}" data-slot-lbl="${esc(slotLabel)}" data-oid="${ord ? esc(ord.id) : ''}">
            <div><strong>${esc(lbl)}${ord?.customerName ? ` · ${esc(ord.customerName)}` : ''}</strong><div class="small muted" style="margin-top:3px">${ord ? `${stBadge}#${ord.tokenNumber} · ${ord.items.reduce((a, i) => a + i.quantity, 0)} item(s) · ${elapsed(ord.createdAtMs)}` : 'Empty — tap to start running bill'}</div></div>
            ${ord ? `<span class="serif gold-hi" style="font-size:18px">${inr(tot)}</span>` : `<span class="gold" style="font-weight:700">+ START</span>`}
          </button>`;
        }).join('')}</div>
        ${(() => {
          const extra = tableOrders.filter((o) => !mode.slots.some(([n]) => n === o.seatSlot));
          if (!extra.length) return '';
          return `<div class="small warn" style="font-weight:700">OTHER OPEN BILLS ON ${esc(sp.name.toUpperCase())}</div>` +
            extra.map((o) => `<button class="seat-row busy" data-open-oid="${esc(o.id)}"><div><strong>${esc(o.seatLabel || `Seat ${o.seatSlot}`)}</strong><div class="small muted">#${o.tokenNumber} · ${o.items.reduce((a, i) => a + i.quantity, 0)} item(s)</div></div><span class="serif gold-hi">${inr(calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand)}</span></button>`).join('');
        })()}
      ` : `
        <p class="small muted" style="margin:0">Select 2 or more FREE indoor tables for a big group combined bill.</p>
        <div class="stack" style="max-height:260px;overflow-y:auto">${allGroupTables.map((t) => {
          const occ = state.activeOrders.some((o) => o.spaceId === t.id || (o.linkedSpaceIds || []).includes(t.id));
          const chk = selectedSet.has(t.id);
          return `<label class="seat-row" style="${chk ? 'border-color:var(--info);background:rgba(80,165,241,0.12)' : ''}">
            <span style="display:flex;align-items:center;gap:8px"><input type="checkbox" style="width:auto" data-merge-cb="${esc(t.id)}" ${chk ? 'checked' : ''} ${occ ? 'disabled' : ''}/><strong>${esc(t.name)}</strong><span class="small muted">· ${t.type === 'outdoor' ? 'Outdoor' : 'Indoor'}</span></span>
            <span class="badge ${occ ? 'badge-danger' : 'badge-free'}">${occ ? 'OCCUPIED' : 'FREE'}</span>
          </label>`;
        }).join('')}</div>
        <input id="tdGroupName" type="text" placeholder="Group / Party Name (Optional)" value="${esc(gName)}" />
        <button id="tdOpenMergeBtn" class="btn btn-info btn-block">OPEN BIG GROUP BILL (${selectedSet.size} TABLES)</button>
      `}
      <div class="dlg-foot"><button class="btn" data-close="tableDialog">Close</button></div>
    `;

    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#tdSplitTab').onclick = () => openTableDialog(spaceId, false, Array.from(selectedSet), gName);
    body.querySelector('#tdMergeTab').onclick = () => openTableDialog(spaceId, true, Array.from(selectedSet), gName);
    body.querySelectorAll('[data-pick-mode]').forEach((b) => b.onclick = async () => {
      await api('/api/pos/table-mode', { method: 'POST', body: JSON.stringify({ spaceId, mode: b.dataset.pickMode }) });
      state.tableModes[spaceId] = b.dataset.pickMode;
      openTableDialog(spaceId, false);
      renderFloor();
    });
    body.querySelectorAll('[data-pick-slot]').forEach((b) => b.onclick = () => {
      const oid = b.dataset.oid;
      $('tableDialog').close();
      if (oid) {
        const ord = state.activeOrders.find((x) => x.id === oid);
        if (ord) openOrder(ord);
      } else {
        openSpace(spaceId, Number(b.dataset.pickSlot), b.dataset.slotLbl);
      }
    });
    body.querySelectorAll('[data-open-oid]').forEach((b) => b.onclick = () => {
      const ord = state.activeOrders.find((x) => x.id === b.dataset.openOid);
      $('tableDialog').close();
      if (ord) openOrder(ord);
    });
    body.querySelectorAll('[data-merge-cb]').forEach((cb) => cb.onchange = () => {
      const curName = body.querySelector('#tdGroupName')?.value || '';
      if (cb.checked) selectedSet.add(cb.dataset.mergeCb);
      else selectedSet.delete(cb.dataset.mergeCb);
      openTableDialog(spaceId, true, Array.from(selectedSet), curName);
    });
    body.querySelector('#tdOpenMergeBtn')?.addEventListener('click', () => {
      const ids = Array.from(selectedSet).sort();
      if (ids.length < 2) { toast('Pick at least 2 free tables'); return; }
      const name = body.querySelector('#tdGroupName')?.value || '';
      $('tableDialog').close();
      draft.orderId = null;
      draft.spaceId = ids[0];
      draft.seatSlot = 0;
      draft.seatLabel = 'Big Group';
      draft.linkedSpaceIds = ids;
      draft.items = [];
      draft.custName = name;
      draft.custPhone = '';
      draft.guests = Math.min(30, ids.length * 4);
      draft.discVal = '';
      draft.discType = 'flat';
      draft.applyGst = !!state.settings.gstEnabledByDefault;
      switchTab('bill');
      toast('Big group opened across ' + ids.length + ' tables');
    });

    if (!$('tableDialog').open) $('tableDialog').showModal();
  }

  function openBillAreaPicker() {
    const tables = state.spaces.filter((s) => s.type === 'table');
    const cabins = state.spaces.filter((s) => s.type === 'cabin');
    const outdoor = state.spaces.filter((s) => s.type === 'outdoor');
    const body = $('tableDialogBody');
    const mkGroup = (title, list) => `
      <div class="small gold" style="font-weight:800;letter-spacing:0.8px;margin-top:8px">${title}</div>
      <div style="display:flex;flex-wrap:wrap;gap:6px">
        ${list.map((sp) => {
          const occ = state.activeOrders.some((o) => o.spaceId === sp.id || (o.linkedSpaceIds || []).includes(sp.id));
          return `<button type="button" class="btn btn-sm ${occ ? 'btn-running' : ''}" data-pick-area="${esc(sp.id)}">${esc(sp.name)} · <span class="${occ ? '' : 'ok'}">${occ ? 'ACTIVE' : 'FREE'}</span></button>`;
        }).join('')}
      </div>`;
    body.innerHTML = `
      <div class="dlg-head">
        <div>
          <h3 class="serif gold" style="margin:0">Start / Open Bill</h3>
          <div class="small muted">Choose Table, Cabin, Outdoor, Takeaway / Parcel or Token</div>
        </div>
        <button type="button" class="xbtn" data-close="tableDialog">✕</button>
      </div>
      <div class="row-2">
        <button type="button" class="btn btn-info" id="bapParcelBtn">Parcel / Takeaway</button>
        <button type="button" class="btn btn-warn" id="bapTokenBtn">Prepaid Token</button>
      </div>
      ${mkGroup('TABLES', tables)}
      ${mkGroup('PRIVATE CABINS', cabins)}
      ${mkGroup('OUTDOOR SEATING', outdoor)}
    `;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#bapParcelBtn').onclick = () => { $('tableDialog').close(); openSpace('PARCEL', 0, ''); };
    body.querySelector('#bapTokenBtn').onclick = () => { $('tableDialog').close(); openTokenComposer(); };
    body.querySelectorAll('[data-pick-area]').forEach((b) => b.onclick = () => {
      const sp = state.spaces.find((s) => s.id === b.dataset.pickArea);
      $('tableDialog').close();
      if (!sp) return;
      const merged = state.activeOrders.find((o) => (o.linkedSpaceIds || []).length >= 2 && o.linkedSpaceIds.includes(sp.id));
      if (merged) { openOrder(merged); return; }
      if (isGroupable(sp)) openTableDialog(sp.id);
      else openSpace(sp.id, 0, '');
    });
    if (!$('tableDialog').open) $('tableDialog').showModal();
  }

  function openSpace(spaceId, seatSlot = 0, seatLabel = '') {
    const sp = state.spaces.find((s) => s.id === spaceId);
    const existing = spaceId === 'PARCEL' ? null
      : isGroupable(sp) && seatSlot > 0 ? state.activeOrders.find((o) => o.spaceId === spaceId && o.seatSlot === seatSlot && !(o.linkedSpaceIds || []).length)
      : state.activeOrders.find((o) => o.spaceId === spaceId && !(o.linkedSpaceIds || []).length);
    if (existing) { openOrder(existing); return; }
    draft.orderId = null;
    draft.tokenNumber = 0;
    draft.status = 'open';
    draft.paymentStatus = spaceId === 'PARCEL' ? 'cod' : '';
    draft.createdAtMs = 0;
    draft.staffName = '';
    draft.deviceName = '';
    draft.spaceId = spaceId;
    draft.seatSlot = isGroupable(sp) ? (seatSlot || 1) : 0;
    draft.seatLabel = isGroupable(sp) ? (seatLabel || `Seat ${draft.seatSlot}`) : '';
    draft.linkedSpaceIds = [];
    draft.items = [];
    draft.custName = '';
    draft.custPhone = '';
    draft.guests = spaceId === 'PARCEL' ? 1 : seatLabel.includes('4') ? 4 : seatLabel.includes('3') ? 3 : seatLabel.includes('2') ? 2 : seatLabel.includes('Solo') ? 1 : 2;
    draft.discVal = '';
    draft.discType = 'flat';
    draft.applyGst = !!state.settings.gstEnabledByDefault;
    billSubTab = 'menu';
    switchTab('bill');
  }

  function openOrder(ord) {
    draft.orderId = ord.id;
    draft.tokenNumber = ord.tokenNumber || 0;
    draft.status = ord.status || 'open';
    draft.paymentStatus = ord.paymentStatus || (ord.orderType === 'parcel' || ord.spaceId === 'PARCEL' ? 'cod' : '');
    draft.createdAtMs = ord.createdAtMs || Date.now();
    draft.staffName = ord.staffName || '';
    draft.deviceName = ord.deviceName || '';
    draft.spaceId = ord.spaceId;
    draft.seatSlot = ord.seatSlot || 0;
    draft.seatLabel = ord.seatLabel || '';
    draft.linkedSpaceIds = [...(ord.linkedSpaceIds || [])];
    draft.items = JSON.parse(JSON.stringify(ord.items || []));
    draft.custName = ord.customerName || '';
    draft.custPhone = ord.customerPhone || '';
    draft.guests = ord.guests || 2;
    draft.discVal = ord.discountValue > 0 ? String(ord.discountValue) : '';
    draft.discType = ord.discountType || 'flat';
    draft.applyGst = !!ord.applyGst;
    billSubTab = 'menu';
    switchTab('bill');
  }

  function currentAreaLabel() {
    if (draft.linkedSpaceIds.length >= 2) {
      return draft.linkedSpaceIds.map((id) => state.spaces.find((s) => s.id === id)?.name || id).join(' + ');
    }
    const sp = state.spaces.find((s) => s.id === draft.spaceId);
    if (!sp) return 'Billing';
    return isGroupable(sp) && draft.seatSlot > 0 ? `${sp.name} · ${draft.seatLabel || `Seat ${draft.seatSlot}`}` : sp.name;
  }

  // ==================== BILLING (Sub-Tabs: Menu | Running | Parcels | Tokens) ====================
  function renderBillingSubPane() {
    const subPane = $('billSubPane');
    const isParcelOrd = (o) => o.orderType === 'parcel' || o.spaceId === 'PARCEL';
    const runningList = state.activeOrders.filter((o) => !isParcelOrd(o));
    const parcelList = state.activeOrders.filter((o) => isParcelOrd(o));
    const tokenList = state.bills
      .filter((b) => b.status !== 'cancelled' && b.orderType === 'token' && istDateIso(b.settledAtMs) === state.todayIst)
      .sort((a, b) => b.settledAtMs - a.settledAtMs);

    if ($('bsubCntRun')) $('bsubCntRun').textContent = runningList.length;
    if ($('bsubCntPar')) $('bsubCntPar').textContent = parcelList.length;
    if ($('bsubCntTok')) $('bsubCntTok').textContent = tokenList.length;

    document.querySelectorAll('.bill-subtab').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.bsub === billSubTab);
      btn.onclick = () => { billSubTab = btn.dataset.bsub; renderBilling(); };
    });

    $('billMenuPane').classList.toggle('hidden', billSubTab !== 'menu');
    subPane.classList.toggle('hidden', billSubTab === 'menu');
    if (billSubTab === 'menu') return false;

    const itemSummary = (items) => (items || []).map((i) => `${i.quantity}× ${esc(i.name)}${i.variantLabel && i.variantLabel !== 'Regular' ? ` (${esc(i.variantLabel)})` : ''}`).join(', ') || 'No items yet';

    if (billSubTab === 'running') {
      subPane.innerHTML = `
        <div class="split-line" style="margin-bottom:10px">
          <div>
            <div class="serif gold" style="font-size:20px">Running &amp; Open Bills (${runningList.length})</div>
            <div class="small muted">Tap <strong>+ Add Dishes</strong> on any table or cabin to add more items.</div>
          </div>
          <button type="button" class="btn btn-running btn-sm" id="bsubNewRunBtn">● + New Running Order</button>
        </div>
        ${runningList.length ? `<div class="bill-sub-grid">${runningList.map((o) => {
          const t = calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand;
          const lbl = (o.linkedSpaceIds || []).length >= 2
            ? o.linkedSpaceIds.map((id) => state.spaces.find((s) => s.id === id)?.name || id).join(' + ')
            : (o.spaceName + (o.seatLabel ? ` · ${o.seatLabel}` : ''));
          return `<div class="bsub-card is-running">
            <div class="split-line">
              <div>
                <div class="serif gold-hi" style="font-size:17px">${esc(lbl)}</div>
                <div class="small muted">#${o.tokenNumber} · ${elapsed(o.createdAtMs)} · ${esc(o.staffName || 'Staff')}${o.customerName ? ` · ${esc(o.customerName)}` : ''}${o.customerPhone ? ` · ${esc(o.customerPhone)}` : ''}</div>
              </div>
              <div style="text-align:right">
                <span class="badge badge-running"><span class="run-dot"></span>${esc((o.status || 'running').toUpperCase())}</span>
                <div class="serif gold-hi" style="font-size:19px;margin-top:3px">${inr(t)}</div>
              </div>
            </div>
            <div class="bsub-items">${itemSummary(o.items)}</div>
            <div class="bsub-actions">
              <button type="button" class="btn btn-gold" data-bs-add="${esc(o.id)}">+ Add Dishes</button>
              <button type="button" class="btn btn-ok" data-bs-settle="${esc(o.id)}">Settle Bill</button>
            </div>
          </div>`;
        }).join('')}</div>` : `<div class="card center" style="padding:30px"><div class="gold" style="font-weight:700">No running dine-in orders right now</div><div class="small muted" style="margin-top:4px">Start one from Floor or click <strong>+ New Running Order</strong> above.</div></div>`}
      `;
      subPane.querySelector('#bsubNewRunBtn')?.addEventListener('click', openRunningPicker);
      subPane.querySelectorAll('[data-bs-add]').forEach((b) => b.onclick = () => {
        const ord = state.activeOrders.find((x) => x.id === b.dataset.bsAdd);
        if (ord) openOrder(ord);
      });
      subPane.querySelectorAll('[data-bs-settle]').forEach((b) => b.onclick = () => {
        const ord = state.activeOrders.find((x) => x.id === b.dataset.bsSettle);
        if (ord) { openOrder(ord); openSettleDialog(); }
      });
      return true;
    }

    if (billSubTab === 'parcels') {
      subPane.innerHTML = `
        <div class="split-line" style="margin-bottom:10px">
          <div>
            <div class="serif info" style="font-size:20px">Active Parcels / Takeaway (${parcelList.length})</div>
            <div class="small muted">Collect payment and mark parcel as <strong>Paid &amp; Delivered</strong> once handed over.</div>
          </div>
          <button type="button" class="btn btn-gold btn-sm" id="bsubNewParcelBtn">+ New Parcel</button>
        </div>
        ${parcelList.length ? `<div class="bill-sub-grid">${parcelList.map((o) => {
          const t = calcTotals(o.items, o.discountValue, o.discountType, o.applyGst).grand;
          const ps = o.paymentStatus === 'paid' ? 'paid' : 'cod';
          const payBadge = ps === 'paid'
            ? `<span class="badge badge-free">✓ PAID</span>`
            : `<span class="badge badge-warn">PAY ON DELIVERY</span>`;
          return `<div class="bsub-card is-parcel">
            <div class="split-line">
              <div>
                <div class="serif gold-hi" style="font-size:17px">${esc(o.spaceName || `Parcel #${o.tokenNumber}`)}</div>
                <div class="small muted">Parcel #${o.tokenNumber} · ${elapsed(o.createdAtMs)}${o.customerName ? ` · ${esc(o.customerName)}` : ''}${o.customerPhone ? ` · <span class="info">${esc(o.customerPhone)}</span>` : ''}</div>
              </div>
              <div style="text-align:right">
                ${payBadge}
                <div class="serif gold-hi" style="font-size:19px;margin-top:3px">${inr(t)}</div>
              </div>
            </div>
            <div style="display:flex;gap:6px;flex-wrap:wrap;align-items:center">
              <span class="small muted" style="font-weight:700">Payment:</span>
              <button type="button" class="chip ${ps === 'paid' ? 'active' : ''}" data-bp-pay="${esc(o.id)}" data-ps="paid" style="${ps === 'paid' ? 'background:var(--ok);border-color:var(--ok);color:#061b12' : ''}">✓ Paid Parcel</button>
              <button type="button" class="chip ${ps === 'cod' ? 'active' : ''}" data-bp-pay="${esc(o.id)}" data-ps="cod" style="${ps === 'cod' ? 'background:var(--warn);border-color:var(--warn);color:#1f1403' : ''}">Pay on Delivery</button>
              <button type="button" class="chip" data-bp-cust="${esc(o.id)}" title="Add or edit customer name &amp; mobile number">👤 ${o.customerName || o.customerPhone ? 'Edit Name / No.' : '+ Name / No.'}</button>
            </div>
            <div class="bsub-items">${itemSummary(o.items)}${o.notes ? `<div class="small warn" style="margin-top:4px">Note: ${esc(o.notes)}</div>` : ''}</div>
            <div class="bsub-actions">
              <button type="button" class="btn btn-outline-gold" data-bp-add="${esc(o.id)}">+ Add Dishes</button>
              <button type="button" class="btn btn-info" data-bp-move="${esc(o.id)}">Move → Table</button>
              <button type="button" class="btn btn-ok" data-bp-paid="${esc(o.id)}">${ps === 'paid' ? '✓ Delivered' : '✓ Paid &amp; Delivered'}</button>
            </div>
          </div>`;
        }).join('')}</div>` : `<div class="card center" style="padding:30px"><div class="info" style="font-weight:700">No active parcels right now</div><div class="small muted" style="margin-top:4px">New Parcel QR orders or counter parcels will appear here.</div></div>`}
      `;
      subPane.querySelector('#bsubNewParcelBtn')?.addEventListener('click', () => openSpace('PARCEL', 0, ''));
      subPane.querySelectorAll('[data-bp-pay]').forEach((b) => b.onclick = async () => {
        try {
          await api(`/api/pos/orders/${encodeURIComponent(b.dataset.bpPay)}/payment-status`, {
            method: 'POST',
            body: JSON.stringify({ paymentStatus: b.dataset.ps })
          });
          await loadBootstrap(true);
          toast(b.dataset.ps === 'paid' ? 'Parcel marked Paid ✓' : 'Parcel marked Pay on Delivery');
        } catch (err) { toast(err.message); }
      });
      subPane.querySelectorAll('[data-bp-add]').forEach((b) => b.onclick = () => {
        const ord = state.activeOrders.find((x) => x.id === b.dataset.bpAdd);
        if (ord) openOrder(ord);
      });
      subPane.querySelectorAll('[data-bp-move]').forEach((b) => b.onclick = () => {
        const ord = state.activeOrders.find((x) => x.id === b.dataset.bpMove);
        if (ord) openMoveDialogForOrder(ord);
      });
      subPane.querySelectorAll('[data-bp-paid]').forEach((b) => b.onclick = () => {
        const ord = state.activeOrders.find((x) => x.id === b.dataset.bpPaid);
        if (ord) { openOrder(ord); openSettleDialog(); }
      });
      subPane.querySelectorAll('[data-bp-cust]').forEach((b) => b.onclick = () => {
        const ord = state.activeOrders.find((x) => x.id === b.dataset.bpCust);
        if (!ord) return;
        openCustomerModal(`Parcel #${ord.tokenNumber} — Customer Details`, ord.customerName || '', ord.customerPhone || '', async (nm, ph) => {
          await api(`/api/pos/orders/${encodeURIComponent(ord.id)}/customer`, {
            method: 'POST',
            body: JSON.stringify({ customerName: nm, customerPhone: ph })
          });
          await loadBootstrap(true);
          toast('Parcel name & number updated ✓');
        });
      });
      return true;
    }

    if (billSubTab === 'tokens') {
      subPane.innerHTML = `
        <div class="split-line" style="margin-bottom:10px">
          <div>
            <div class="serif warn" style="font-size:20px">Today's Prepaid Tokens (${tokenList.length})</div>
            <div class="small muted">Mark each prepaid token as <strong>Running Order</strong> while preparing, or <strong>Delivered</strong> once served.</div>
          </div>
          <button type="button" class="btn btn-warn btn-sm" id="bsubNewTokBtn">+ New Token</button>
        </div>
        ${tokenList.length ? `<div class="bill-sub-grid">${tokenList.map((b) => {
          const ts = b.tokenStatus || '';
          const badge = ts === 'delivered'
            ? `<span class="badge badge-free">✓ DELIVERED</span>`
            : ts === 'running'
              ? `<span class="badge badge-running"><span class="run-dot"></span>RUNNING</span>`
              : `<span class="badge badge-warn">PREPAID</span>`;
          return `<div class="bsub-card ${ts === 'delivered' ? 'is-delivered' : ts === 'running' ? 'is-running' : ''}">
            <div class="split-line">
              <div>
                <div class="serif gold-hi" style="font-size:17px">Token #${b.tokenNumber}</div>
                <div class="small muted">${istTimeShort(b.settledAtMs)} · ${esc(b.paymentMode)}${b.customerName ? ` · ${esc(b.customerName)}` : ''}${b.customerPhone ? ` · <span class="info">${esc(b.customerPhone)}</span>` : ''}</div>
              </div>
              <div style="text-align:right">
                ${badge}
                <div class="serif gold-hi" style="font-size:19px;margin-top:3px">${inr(b.grandTotal)}</div>
              </div>
            </div>
            <div class="bsub-items">${itemSummary(b.items)}</div>
            <div class="bsub-actions">
              <button type="button" class="btn ${ts === 'running' ? 'btn-running' : 'btn-outline-gold'}" data-bt-st="${esc(b.id)}" data-st="running">● Running Order</button>
              <button type="button" class="btn btn-ok" data-bt-st="${esc(b.id)}" data-st="delivered">✓ Delivered</button>
              <button type="button" class="btn btn-sm" style="flex:0 0 auto;min-width:auto" data-bt-cust="${esc(b.id)}" title="Add or edit customer name &amp; mobile number">👤</button>
              <button type="button" class="btn btn-sm" style="flex:0 0 auto;min-width:auto" data-bt-rep="${esc(b.id)}" title="Reprint Token">⎙</button>
            </div>
          </div>`;
        }).join('')}</div>` : `<div class="card center" style="padding:30px"><div class="warn" style="font-weight:700">No tokens issued today yet</div><div class="small muted" style="margin-top:4px">Click <strong>+ New Token</strong> to create a prepaid token.</div></div>`}
      `;
      subPane.querySelector('#bsubNewTokBtn')?.addEventListener('click', openTokenComposer);
      subPane.querySelectorAll('[data-bt-st]').forEach((b) => b.onclick = async () => {
        try {
          await api(`/api/pos/bills/${encodeURIComponent(b.dataset.btSt)}/token-status`, {
            method: 'POST',
            body: JSON.stringify({ status: b.dataset.st })
          });
          await loadBootstrap(true);
          toast(b.dataset.st === 'delivered' ? 'Token marked Delivered ✓' : 'Token marked Running Order ●');
        } catch (err) { toast(err.message); }
      });
      subPane.querySelectorAll('[data-bt-rep]').forEach((b) => b.onclick = () => previewJob('token', b.dataset.btRep));
      subPane.querySelectorAll('[data-bt-cust]').forEach((b) => b.onclick = () => {
        const tok = state.bills.find((x) => x.id === b.dataset.btCust);
        if (!tok) return;
        openCustomerModal(`Token #${tok.tokenNumber} — Customer Details`, tok.customerName || '', tok.customerPhone || '', async (nm, ph) => {
          await api(`/api/pos/bills/${encodeURIComponent(tok.id)}/customer`, {
            method: 'POST',
            body: JSON.stringify({ customerName: nm, customerPhone: ph })
          });
          await loadBootstrap(true);
          toast('Token name & number updated ✓');
        });
      });
      return true;
    }
    return false;
  }

  function renderBilling() {
    if (renderBillingSubPane()) return;

    const isBevItem = (m) => m.categoryId === 'cat-beverages' || m.diet === 'drink' ||
      String(state.categories.find((c) => c.id === m.categoryId)?.group || '').toLowerCase().includes('beverage');
    const isChineseItem = (m) => {
      const sub = String(m.subCategory || '').toLowerCase();
      const nm = String(m.name || '').toLowerCase();
      return sub === 'chinese' || sub === 'chowmin' || sub === 'combos' ||
        nm.includes('chowmin') || nm.includes('noodle') || nm.includes('combo') ||
        nm.includes('munchurian') || nm.includes('manchurian') || nm.includes('chilli');
    };
    const dietMatches = (m) => {
      if (menuDiet === 'all') return true;
      if (menuDiet === 'beverage') return isBevItem(m);
      if (menuDiet === 'chinese') return isChineseItem(m);
      return m.diet === menuDiet;
    };

    const baseDiets = [['all', 'All'], ['veg', 'Veg'], ['nonveg', 'Non-Veg'], ['egg', 'Egg'], ['beverage', 'Beverage'], ['chinese', 'Chinese']];
    $('dietChips').innerHTML = baseDiets
      .map(([k, l]) => `<button class="chip ${menuDiet === k ? 'active' : ''}" data-diet="${k}">${l}</button>`).join('');
    $('dietChips').querySelectorAll('[data-diet]').forEach((b) => b.onclick = () => { menuDiet = b.dataset.diet; renderBilling(); });

    const catById = Object.fromEntries(state.categories.map((c) => [c.id, c]));
    const dietMatched = state.menuItems.filter(dietMatches);
    const catCount = (cid) => dietMatched.filter((m) => m.categoryId === cid).length;

    // "None" FIRST (default — uncluttered!), then "All", then generic categories (12–13+), then "Show More" strictly last
    const noneOn = menuCat === 'NONE' && !menuSearch.trim();
    const noneChip = `<button class="chip ${noneOn ? 'active' : ''}" data-cat="NONE">None</button>`;
    const allChip = `<button class="chip ${menuCat === 'ALL' ? 'active' : ''}" data-cat="ALL">All<span class="chip-cnt">(${dietMatched.length})</span></button>`;
    const catChipsHtml = state.categories
      .map((c) => `<button class="chip ${menuCat === c.id ? 'active' : ''}" data-cat="${esc(c.id)}">${esc(c.name)}<span class="chip-cnt">(${catCount(c.id)})</span></button>`)
      .join('');
    const showMoreBtn = `<button class="chip chip-show-more ${menuCat === 'SHOW_MORE' ? 'active' : ''}" data-cat="SHOW_MORE">Show More<span class="chip-cnt">(${dietMatched.length})</span></button>`;
    $('catChips').innerHTML = noneChip + allChip + catChipsHtml + showMoreBtn;
    $('catChips').querySelectorAll('[data-cat]').forEach((b) => b.onclick = () => {
      menuCat = b.dataset.cat;
      renderBilling();
    });

    const q = menuSearch.trim().toLowerCase();
    const isSel = (m) => draft.items.some((i) => i.menuItemId === m.id && i.quantity > 0);
    const filtered = (!q && menuCat === 'NONE') ? [] : state.menuItems.filter((m) =>
      dietMatches(m) &&
      (q || menuCat === 'ALL' || menuCat === 'SHOW_MORE' || m.categoryId === menuCat) &&
      (!q || m.name.toLowerCase().includes(q) || (catById[m.categoryId]?.name || '').toLowerCase().includes(q) || (m.subCategory || '').toLowerCase().includes(q))
    ).sort((a, b) => (isSel(b) ? 1 : 0) - (isSel(a) ? 1 : 0));

    $('menuGrid').innerHTML = (!q && menuCat === 'NONE')
      ? `<div class="card center" style="grid-column:1 / -1;padding:28px 18px">
          <div class="gold" style="font-weight:700;font-size:15px">Menu hidden (None selected)</div>
          <div class="small muted" style="margin-top:4px">Pick a category above, type in Search, or click <strong>Show More</strong> to browse all ${dietMatched.length} dishes.</div>
        </div>`
      : filtered.map((m) => {
      const sel = draft.items.some((i) => i.menuItemId === m.id && i.quantity > 0);
      return `<div class="dish-card ${sel ? 'selected' : ''} ${!m.available ? 'soldout' : ''}">
        <div class="dish-head"><span class="diet-dot ${esc(m.diet)}"></span><span>${esc(m.name)}${!m.available ? ' (Sold)' : ''}</span></div>
        <div class="variants-row">${m.variants.map((v) => {
          const line = draft.items.find((i) => i.menuItemId === m.id && i.variantLabel === v.label && Number(i.unitPrice) === Number(v.price));
          const qty = line ? line.quantity : 0;
          const vNameHtml = v.label && v.label !== 'Regular' ? `<span class="vname">${esc(v.label)}</span>` : '';
          const ctrl = qty > 0
            ? `<span class="qbox">
                <button type="button" class="qbtn" data-adj="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" data-d="-1" aria-label="Remove one">−</button>
                <span class="qnum" data-set-qty="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" title="Click to enter exact quantity" style="cursor:pointer;text-decoration:underline dotted">${qty}</span>
                <button type="button" class="qbtn" data-adj="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" data-d="1" aria-label="Add one">+</button>
              </span>`
            : `<button type="button" class="add-btn" ${!m.available ? 'disabled' : ''} data-adj="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" data-d="1">+ ADD</button>`;
          return `<div class="vrow ${qty > 0 ? 'has' : ''} ${!m.available ? 'disabled' : ''}">
            <span class="vlbl">${vNameHtml}<span class="vprice">${inr(v.price)}</span></span>
            ${ctrl}
          </div>`;
        }).join('')}</div>
      </div>`;
    }).join('');

    $('menuGrid').querySelectorAll('[data-adj]').forEach((b) => b.onclick = () => {
      const m = state.menuItems.find((x) => x.id === b.dataset.adj);
      if (!m) return;
      adjustDraftItem(m.id, m.name, b.dataset.vl, m.diet, Number(b.dataset.vp), Number(b.dataset.d));
    });
    $('menuGrid').querySelectorAll('[data-set-qty]').forEach((el) => el.onclick = () => {
      const m = state.menuItems.find((x) => x.id === el.dataset.setQty);
      if (!m) return;
      const cur = Number(el.textContent) || 1;
      const raw = prompt(`Enter quantity for ${m.name} (${el.dataset.vl}):`, String(cur));
      if (raw === null) return;
      const val = parseInt(raw.trim(), 10);
      if (isNaN(val) || val < 0 || val > 999) { toast('Enter a valid quantity (0–999)'); return; }
      adjustDraftItem(m.id, m.name, el.dataset.vl, m.diet, Number(el.dataset.vp), val - cur);
    });

    // Cart pane
    const sp = state.spaces.find((s) => s.id === draft.spaceId);
    const totalQty = draft.items.reduce((a, i) => a + i.quantity, 0);
    const t = calcTotals(draft.items, draft.discVal, draft.discType, draft.applyGst);

    const unsentQty = draft.items.reduce((a, i) => a + Math.max(0, i.quantity - (i.sentToKitchenQty || 0)), 0);
    const isRunning = draft.orderId && draft.status === 'running';
    $('cartHeader').innerHTML = `<div>
      <div class="cart-title">${esc(currentAreaLabel())}</div>
      <div class="small muted">${totalQty} item(s) · By ${esc(draft.staffName || staffName || 'Counter')}${draft.deviceName ? ` (${esc(draft.deviceName)})` : ''}</div>
      ${isRunning ? `<div class="running-banner"><span class="run-dot"></span>RUNNING BILL ${draft.tokenNumber ? `#${draft.tokenNumber}` : ''} · ${elapsed(draft.createdAtMs)}${unsentQty > 0 ? ` · ${unsentQty} new to add` : ''}</div>` : ''}
      ${draft.linkedSpaceIds.length >= 2 ? `<div class="merged-banner">BIG GROUP MERGED (${draft.linkedSpaceIds.length} TABLES)</div>` : ''}
    </div>`;

    const cRow = $('cabinFeeRow');
    if (sp?.type === 'cabin') {
      const rate = Number(state.settings.cabinHourlyRate || 300);
      cRow.classList.remove('hidden');
      cRow.innerHTML = `<span class="small gold">Cabin Fee:</span>` + [[0.5, '30m'], [1, '1h'], [1.5, '1.5h'], [2, '2h'], [3, '3h']]
        .map(([h, l]) => `<button class="btn btn-sm btn-gold-soft" data-cfee="${h}">${l} ₹${Math.round(rate * h)}</button>`).join('');
      cRow.querySelectorAll('[data-cfee]').forEach((b) => b.onclick = () => {
        const h = Number(b.dataset.cfee), fee = Math.round(rate * h);
        draft.items = draft.items.filter((i) => i.menuItemId !== 'cabin-fee');
        draft.items.push({ lineId: 'cab-' + Date.now(), menuItemId: 'cabin-fee', name: `${sp.name} Booking`, variantLabel: h % 1 === 0 ? `${h} hr` : `${h} hrs`, diet: 'veg', unitPrice: fee, quantity: 1, note: '', sentToKitchenQty: 1 });
        renderBilling();
        toast(`Added ${sp.name} fee (${inr(fee)})`);
      });
    } else if (sp?.type === 'parcel') {
      const ps = draft.paymentStatus === 'paid' ? 'paid' : 'cod';
      cRow.classList.remove('hidden');
      cRow.innerHTML = `<span class="small info" style="font-weight:700">Parcel Payment:</span>` +
        `<button type="button" class="btn btn-sm ${ps === 'paid' ? 'btn-ok' : ''}" data-draft-ps="paid">✓ Paid Parcel</button>` +
        `<button type="button" class="btn btn-sm ${ps === 'cod' ? 'btn-warn' : ''}" data-draft-ps="cod">Pay on Delivery</button>`;
      cRow.querySelectorAll('[data-draft-ps]').forEach((b) => b.onclick = () => {
        draft.paymentStatus = b.dataset.draftPs;
        renderBilling();
      });
    } else cRow.classList.add('hidden');

    $('custPhone').value = draft.custPhone;
    $('custName').value = draft.custName;
    if ($('custGuests')) $('custGuests').value = draft.guests;
    $('discVal').value = draft.discVal;
    $('discTypeBtn').textContent = draft.discType === 'flat' ? '₹' : '%';
    const gstPct = Number(state.settings.cgstPercent) + Number(state.settings.sgstPercent);
    $('gstToggleBtn').textContent = draft.applyGst ? `GST ON (${gstPct}%)` : 'GST OFF (0%)';
    $('gstToggleBtn').className = 'btn btn-sm ' + (draft.applyGst ? 'btn-gold-soft' : '');

    $('cartLines').innerHTML = draft.items.length ? draft.items.map((l, idx) => `
      <div class="cart-line">
        <div style="flex:1;min-width:0">
          <div style="font-weight:600;font-size:12.5px"><button type="button" class="xbtn" data-edit-line-qty="${idx}" title="Click to enter exact quantity" style="padding:1px 6px;margin-right:4px;font-weight:800;color:var(--gold);border:1px solid var(--gold-border);border-radius:5px">${l.quantity}×</button>${esc(l.name)}${l.variantLabel && l.variantLabel !== 'Regular' ? ` <span class="muted">(${esc(l.variantLabel)})</span>` : ''}</div>
          ${l.sentToKitchenQty < l.quantity && l.menuItemId !== 'cabin-fee' ? `<div class="small warn">NEW ${l.quantity - l.sentToKitchenQty} (unsent KOT)</div>` : ''}
        </div>
        <div style="display:flex;align-items:center;gap:6px">
          <strong class="gold-hi">${inr(l.unitPrice * l.quantity)}</strong>
          <button class="xbtn danger" data-rm-line="${idx}" title="Remove one">−</button>
        </div>
      </div>`).join('') : `<div class="muted center small" style="padding:20px 0">Select dishes from the menu or tap + Custom Drink.</div>`;
    $('cartLines').querySelectorAll('[data-edit-line-qty]').forEach((b) => b.onclick = () => {
      const idx = Number(b.dataset.editLineQty);
      const line = draft.items[idx]; if (!line) return;
      const raw = prompt(`Enter quantity for ${line.name}:`, String(line.quantity));
      if (raw === null) return;
      const val = parseInt(raw.trim(), 10);
      if (isNaN(val) || val < 0 || val > 999) { toast('Enter a valid quantity (0–999)'); return; }
      if (val === 0) draft.items.splice(idx, 1); else line.quantity = val;
      renderBilling();
    });
    $('cartLines').querySelectorAll('[data-rm-line]').forEach((b) => b.onclick = () => {
      const idx = Number(b.dataset.rmLine);
      if (draft.items[idx].quantity <= 1) draft.items.splice(idx, 1);
      else draft.items[idx].quantity--;
      renderBilling();
    });

    $('cartTotals').innerHTML = `
      <div class="sum-line"><span>Subtotal</span><span>${inr(t.subtotal, true)}</span></div>
      ${t.disc > 0 ? `<div class="sum-line"><span>Discount</span><span>-${inr(t.disc, true)}</span></div>` : ''}
      ${draft.applyGst ? `<div class="sum-line"><span>CGST + SGST</span><span>${inr(t.cgst + t.sgst, true)}</span></div>` : ''}
      ${Math.abs(t.roundOff) >= 0.01 ? `<div class="sum-line"><span>Round Off</span><span>${t.roundOff >= 0 ? '+' : ''}${inr(t.roundOff, true)}</span></div>` : ''}
      <div class="sum-grand"><span>TOTAL</span><span>${inr(t.grand)}</span></div>
    `;
    const rbBtn = $('runningBillBtn');
    if (rbBtn) {
      rbBtn.textContent = (draft.orderId && draft.status === 'running')
        ? (unsentQty > 0 ? `● Add ${unsentQty} New as (Running) (${inr(t.grand)})` : `● Save as (Running) (${inr(t.grand)})`)
        : `● Add as (Running) (${inr(t.grand)})`;
    }
    $('openSettleBtn').textContent = `SETTLE BILL (${inr(t.grand)})`;
  }

  function adjustDraftItem(menuItemId, name, variantLabel, diet, unitPrice, delta) {
    const idx = draft.items.findIndex((i) => i.menuItemId === menuItemId && i.variantLabel === variantLabel && Number(i.unitPrice) === unitPrice);
    if (idx >= 0) {
      const nq = draft.items[idx].quantity + delta;
      if (nq <= 0) draft.items.splice(idx, 1);
      else draft.items[idx].quantity = nq;
    } else if (delta > 0) {
      draft.items.push({ lineId: 'ln-' + Math.random().toString(36).slice(2, 9), menuItemId, name, variantLabel, diet, unitPrice, quantity: delta, note: '', sentToKitchenQty: 0 });
    }
    renderBilling();
  }

  async function saveDraftOrder(silent = false, forceStatus = null) {
    if (!draft.items.length) { if (!silent) toast('Add at least one dish first'); return null; }
    const res = await api('/api/pos/orders/save', {
      method: 'POST',
      body: JSON.stringify({
        orderId: draft.orderId,
        spaceId: draft.spaceId,
        seatSlot: draft.seatSlot,
        seatLabel: draft.seatLabel,
        linkedSpaceIds: draft.linkedSpaceIds,
        customerName: draft.custName,
        customerPhone: draft.custPhone,
        guests: Number(draft.guests) || 1,
        discountValue: Number(draft.discVal) || 0,
        discountType: draft.discType,
        applyGst: draft.applyGst,
        staffName: draft.staffName || staffName || 'Counter',
        items: draft.items,
        status: forceStatus || undefined,
        paymentStatus: draft.spaceId === 'PARCEL' ? (draft.paymentStatus || 'cod') : undefined
      })
    });
    draft.orderId = res.order.id;
    draft.tokenNumber = res.order.tokenNumber || 0;
    draft.status = res.order.status || 'open';
    draft.createdAtMs = res.order.createdAtMs || Date.now();
    draft.staffName = res.order.staffName || '';
    draft.deviceName = res.order.deviceName || '';
    await loadBootstrap(true);
    if (!silent) {
      const msg = forceStatus === 'running'
        ? `Added as (Running) on ${res.order.spaceName} (${res.order.items.reduce((a, i) => a + i.quantity, 0)} items)`
        : `Saved ${res.order.spaceName} (#${res.order.tokenNumber})`;
      toast(msg);
    }
    return res.order;
  }

  function resetDraft() {
    draft.orderId = null; draft.tokenNumber = 0; draft.status = 'open'; draft.createdAtMs = 0;
    draft.spaceId = ''; draft.seatSlot = 0;
    draft.staffName = ''; draft.deviceName = '';
    draft.linkedSpaceIds = []; draft.seatLabel = '';
    draft.items = []; draft.custName = ''; draft.custPhone = ''; draft.discVal = '';
  }

  async function printJob(kind, id, dryRun = false, onlyNew = true, modeOverride = null, includeQr = false) {
    try {
      const payload = { kind, id, dryRun, onlyNew, includeQr: !!includeQr };
      if (modeOverride) payload.modeOverride = modeOverride;
      const res = await api('/api/pos/print', { method: 'POST', body: JSON.stringify(payload) });
      lastPreviewPrintJob = { kind, id };
      $('previewTitle').textContent = kind === 'kot' ? 'KOT (Normal Height)' : kind === 'token' ? 'Prepaid Token' : kind === 'test' ? 'Test Slip' : (includeQr ? '58mm Bill Slip + UPI QR' : '58mm Bill Slip');
      $('previewPaper').textContent = res.previewText || '';
      $('previewMsg').textContent = res.message || '';
      $('previewPrintBtn').onclick = () => printJob(kind, id, false, false, 'usb-raw', includeQr);
      const btBtn = $('previewPrintBtBtn');
      if (btBtn) btBtn.onclick = () => printJob(kind, id, false, false, 'serial-com', includeQr);
      if (!$('previewDialog').open) $('previewDialog').showModal();
      if (!dryRun) toast(res.success ? res.message : `Print warning: ${res.message}`);
    } catch (e) {
      toast(e.message);
    }
  }
  const previewJob = (kind, id) => printJob(kind, id, true, false);

  // ==================== CUSTOM BEVERAGE ====================
  function openCustomDrink() {
    $('drinkPresets').innerHTML = DRINK_PRESETS.map((p) => `<button type="button" class="chip" data-dp="${esc(p)}">${esc(p)}</button>`).join('');
    $('drinkPresets').querySelectorAll('[data-dp]').forEach((b) => b.onclick = () => { $('drinkName').value = b.dataset.dp; });
    $('drinkQuickPrices').innerHTML = [10, 20, 25, 30, 40, 45, 50, 60, 80, 100].map((p) => `<button type="button" class="chip" data-dq="${p}">₹${p}</button>`).join('');
    $('drinkQuickPrices').querySelectorAll('[data-dq]').forEach((b) => b.onclick = () => { $('drinkPrice').value = b.dataset.dq; });
    $('drinkPrice').value = ''; $('drinkQty').value = '1'; $('drinkSaveMenu').checked = false;
    $('drinkDialog').showModal();
  }

  // ==================== FLOOR-ONLY PREPAID TOKEN ====================
  function openTokenComposer() {
    tokItems = []; tokSearch = ''; tokMode = 'Cash'; tokGst = false; tokPhone = ''; tokName = '';
    renderTokenComposer();
    $('tokenDialog').showModal();
  }
  function renderTokenComposer() {
    const t = calcTotals(tokItems, 0, 'flat', tokGst);
    const q = tokSearch.trim().toLowerCase();
    const isItemChecked = (m) => tokItems.some((i) => i.menuItemId === m.id && i.quantity > 0);
    const list = state.menuItems
      .filter((m) => m.available && (!q || m.name.toLowerCase().includes(q)))
      .sort((a, b) => (isItemChecked(b) ? 1 : 0) - (isItemChecked(a) ? 1 : 0))
      .slice(0, 30);
    const body = $('tokenDialogBody');
    body.innerHTML = `
      <div class="dlg-head"><h3 class="serif warn">New Prepaid Token</h3><button type="button" class="xbtn" data-close="tokenDialog">✕</button></div>
      <div class="small muted">Check/uncheck items below, click any quantity to enter manually. Prints restaurant name, Token # (PREPAID), dish, time &amp; phone/name.</div>
      <div class="toolbar-row" style="flex-wrap:wrap;gap:6px">
        <input id="tokSearchIn" type="search" placeholder="Search dish…" value="${esc(tokSearch)}" style="flex:1;min-width:150px" />
        <button type="button" class="btn btn-sm" id="tokSelAllBtn">Select All</button>
        <button type="button" class="btn btn-sm btn-danger-outline" id="tokClearAllBtn">Clear All</button>
        <button type="button" class="btn btn-info btn-sm" id="tokCustomDrinkBtn">+ Drink</button>
      </div>
      <div class="menu-grid" style="max-height:240px;overflow-y:auto;grid-template-columns:repeat(auto-fill,minmax(210px,1fr))">${list.map((m) => {
        const checked = isItemChecked(m);
        return `
        <div class="dish-card ${checked ? 'selected' : ''}" style="padding:8px">
          <label class="dish-head" style="font-size:12px;cursor:pointer;display:flex;align-items:center;gap:6px">
            <input type="checkbox" data-tk-chk="${esc(m.id)}" ${checked ? 'checked' : ''} style="width:16px;height:16px;accent-color:var(--warn)" />
            <span class="diet-dot ${esc(m.diet)}"></span><span style="flex:1">${esc(m.name)}</span>
          </label>
          <div class="variants-row">${m.variants.slice(0, 2).map((v) => {
            const ex = tokItems.find((i) => i.menuItemId === m.id && i.variantLabel === v.label && Number(i.unitPrice) === Number(v.price));
            const qty = ex ? ex.quantity : 0;
            const vNameHtml = v.label && v.label !== 'Regular' ? `<span class="vname">${esc(v.label)}</span>` : '';
            const ctrl = qty > 0
              ? `<span class="qbox" style="height:28px">
                  <button type="button" class="qbtn" style="height:28px;width:26px" data-tk-adj="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" data-d="-1">−</button>
                  <span class="qnum" data-tk-set="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" title="Click to enter exact qty" style="cursor:pointer;text-decoration:underline dotted">${qty}</span>
                  <button type="button" class="qbtn" style="height:28px;width:26px" data-tk-adj="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" data-d="1">+</button>
                </span>`
              : `<button type="button" class="add-btn" style="height:28px;min-width:52px;font-size:11px;padding:0 8px" data-tk-adj="${esc(m.id)}" data-vl="${esc(v.label)}" data-vp="${v.price}" data-d="1">+ ADD</button>`;
            return `<div class="vrow ${qty > 0 ? 'has' : ''}" style="min-height:34px;padding:3px 4px 3px 8px">
              <span class="vlbl">${vNameHtml}<span class="vprice" style="font-size:12.5px">${inr(v.price)}</span></span>
              ${ctrl}
            </div>`;
          }).join('')}</div>
        </div>`;
      }).join('')}</div>
      ${tokItems.length ? `<div class="cart-lines" style="max-height:130px">${tokItems.map((l, i) => `<div class="cart-line"><span><button type="button" class="xbtn" data-tk-edit="${i}" title="Click to enter exact qty" style="padding:1px 6px;margin-right:4px;font-weight:800;color:var(--warn);border:1px solid var(--gold-border);border-radius:5px">${l.quantity}×</button>${esc(l.name)}</span><span><strong class="gold-hi">${inr(l.unitPrice * l.quantity)}</strong> <button class="xbtn danger" data-tk-rm="${i}" title="Remove item">✕</button></span></div>`).join('')}</div>` : ''}
      <div class="row-2">
        <label class="field">Customer Name (Optional)<input id="tokNameIn" type="text" placeholder="e.g. Guest Name" value="${esc(tokName)}" /></label>
        <label class="field">Mobile Number (Optional)<input id="tokPhoneIn" type="tel" placeholder="+91 98XXXXXXXX" value="${esc(tokPhone)}" /></label>
      </div>
      <div class="split-line">
        <label class="check-row"><input id="tokGstChk" type="checkbox" ${tokGst ? 'checked' : ''}/> Include GST</label>
        <div class="chips-row">${['Cash', 'UPI', 'Card'].map((m) => `<button type="button" class="chip ${tokMode === m ? 'active' : ''}" data-tk-mode="${m}">${m}</button>`).join('')}</div>
        <strong class="serif gold-hi" style="font-size:21px">${inr(t.grand)}</strong>
      </div>
      ${tokMode === 'UPI' && t.grand > 0 && buildUpiUri(t.grand, 'Prepaid Token') ? `<div class="center" style="background:#fff;border-radius:10px;padding:10px;width:fit-content;margin:0 auto">${window.BMQR.toSvg(buildUpiUri(t.grand, 'Prepaid Token'), 150)}<div style="color:#333;font-size:11px;font-weight:700">${esc(state.settings.upiId)}</div></div>` : ''}
      <div class="dlg-foot">
        <button class="btn" data-close="tokenDialog">Close</button>
        <button class="btn btn-ok" id="tokSaveNoPrint">Save (No Print)</button>
        <button class="btn btn-warn" id="tokPrintBtn">Collect &amp; Print Token</button>
      </div>
    `;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#tokSearchIn').oninput = (e) => { tokSearch = e.target.value; renderTokenComposer(); const inp = body.querySelector('#tokSearchIn'); inp.focus(); inp.setSelectionRange(tokSearch.length, tokSearch.length); };
    body.querySelector('#tokPhoneIn').oninput = (e) => { tokPhone = e.target.value; };
    body.querySelector('#tokNameIn').oninput = (e) => { tokName = e.target.value; };
    body.querySelector('#tokGstChk').onchange = (e) => { tokGst = e.target.checked; renderTokenComposer(); };
    body.querySelectorAll('[data-tk-mode]').forEach((b) => b.onclick = () => { tokMode = b.dataset.tkMode; renderTokenComposer(); });
    body.querySelector('#tokSelAllBtn').onclick = () => {
      list.forEach((m) => {
        if (!isItemChecked(m) && m.variants?.length) {
          const v = m.variants[0];
          tokItems.push({ lineId: 'tk-' + Math.random().toString(36).slice(2, 8), menuItemId: m.id, name: m.name, variantLabel: v.label, diet: m.diet, unitPrice: v.price, quantity: 1, note: '', sentToKitchenQty: 0 });
        }
      });
      renderTokenComposer();
    };
    body.querySelector('#tokClearAllBtn').onclick = () => { tokItems = []; renderTokenComposer(); };
    body.querySelectorAll('[data-tk-chk]').forEach((chk) => chk.onchange = () => {
      const m = state.menuItems.find((x) => x.id === chk.dataset.tkChk); if (!m) return;
      if (chk.checked) {
        if (!isItemChecked(m) && m.variants?.length) {
          const v = m.variants[0];
          tokItems.push({ lineId: 'tk-' + Math.random().toString(36).slice(2, 8), menuItemId: m.id, name: m.name, variantLabel: v.label, diet: m.diet, unitPrice: v.price, quantity: 1, note: '', sentToKitchenQty: 0 });
        }
      } else {
        tokItems = tokItems.filter((i) => i.menuItemId !== m.id);
      }
      renderTokenComposer();
    });
    body.querySelectorAll('[data-tk-adj]').forEach((b) => b.onclick = () => {
      const m = state.menuItems.find((x) => x.id === b.dataset.tkAdj); if (!m) return;
      const vl = b.dataset.vl, vp = Number(b.dataset.vp), delta = Number(b.dataset.d);
      const idx = tokItems.findIndex((i) => i.menuItemId === m.id && i.variantLabel === vl && Number(i.unitPrice) === vp);
      if (delta > 0) {
        if (idx >= 0) tokItems[idx].quantity++;
        else tokItems.push({ lineId: 'tk-' + Math.random().toString(36).slice(2, 8), menuItemId: m.id, name: m.name, variantLabel: vl, diet: m.diet, unitPrice: vp, quantity: 1, note: '', sentToKitchenQty: 0 });
      } else if (idx >= 0) {
        if (tokItems[idx].quantity <= 1) tokItems.splice(idx, 1);
        else tokItems[idx].quantity--;
      }
      renderTokenComposer();
    });
    body.querySelectorAll('[data-tk-set]').forEach((el) => el.onclick = () => {
      const m = state.menuItems.find((x) => x.id === el.dataset.tkSet); if (!m) return;
      const vl = el.dataset.vl, vp = Number(el.dataset.vp);
      const idx = tokItems.findIndex((i) => i.menuItemId === m.id && i.variantLabel === vl && Number(i.unitPrice) === vp);
      const cur = idx >= 0 ? tokItems[idx].quantity : 1;
      const raw = prompt(`Enter quantity for ${m.name}:`, String(cur));
      if (raw === null) return;
      const val = parseInt(raw.trim(), 10);
      if (isNaN(val) || val < 0 || val > 999) { toast('Enter a valid quantity (0–999)'); return; }
      if (val === 0 && idx >= 0) tokItems.splice(idx, 1);
      else if (val > 0 && idx >= 0) tokItems[idx].quantity = val;
      renderTokenComposer();
    });
    body.querySelectorAll('[data-tk-edit]').forEach((b) => b.onclick = () => {
      const i = Number(b.dataset.tkEdit); const line = tokItems[i]; if (!line) return;
      const raw = prompt(`Enter quantity for ${line.name}:`, String(line.quantity));
      if (raw === null) return;
      const val = parseInt(raw.trim(), 10);
      if (isNaN(val) || val < 0 || val > 999) { toast('Enter a valid quantity (0–999)'); return; }
      if (val === 0) tokItems.splice(i, 1); else line.quantity = val;
      renderTokenComposer();
    });
    body.querySelectorAll('[data-tk-rm]').forEach((b) => b.onclick = () => {
      tokItems.splice(Number(b.dataset.tkRm), 1);
      renderTokenComposer();
    });
    body.querySelector('#tokCustomDrinkBtn').onclick = () => {
      const dn = prompt('Drink name (e.g. Cold Drink, Water):', 'Cold Drink'); if (!dn) return;
      const dp = Number(prompt('Price (₹):', '25')); if (!dp || dp <= 0) return;
      tokItems.push({ lineId: 'tkd-' + Date.now(), menuItemId: 'custom-bev-' + Date.now(), name: dn.trim(), variantLabel: 'Beverage', diet: 'veg', unitPrice: dp, quantity: 1, note: '', sentToKitchenQty: 0 });
      renderTokenComposer();
    };
    const submitTok = async (printToken) => {
      if (!tokItems.length) { toast('Add at least one dish'); return; }
      const res = await api('/api/pos/tokens/issue', {
        method: 'POST',
        body: JSON.stringify({ items: tokItems, customerPhone: tokPhone, customerName: tokName, paymentMode: tokMode, applyGst: tokGst, printToken, staffName: staffName || 'Counter' })
      });
      $('tokenDialog').close();
      await loadBootstrap(true);
      toast(`Prepaid Token #${res.bill.tokenNumber} collected (${inr(res.bill.grandTotal)})`);
      if (printToken && res.printResult) {
        $('previewTitle').textContent = `Prepaid Token #${res.bill.tokenNumber}`;
        $('previewPaper').textContent = res.printResult.previewText;
        $('previewMsg').textContent = res.printResult.message;
        $('previewPrintBtn').onclick = () => printJob('token', res.bill.id, false, false, 'usb-raw');
        const btBtn = $('previewPrintBtBtn');
        if (btBtn) btBtn.onclick = () => printJob('token', res.bill.id, false, false, 'serial-com');
        $('previewDialog').showModal();
      }
    };
    body.querySelector('#tokSaveNoPrint').onclick = () => submitTok(false);
    body.querySelector('#tokPrintBtn').onclick = () => submitTok(true);
  }

  function openMoveDialogForOrder(ord) {
    const opts = state.spaces.filter((s) => s.id !== ord.spaceId && (s.type === 'parcel' ||
      (isGroupable(s) && !state.activeOrders.some((o) => (o.linkedSpaceIds || []).includes(s.id)) && state.activeOrders.filter((o) => o.spaceId === s.id && !(o.linkedSpaceIds || []).length).length < 4) ||
      !state.activeOrders.some((o) => o.spaceId === s.id || (o.linkedSpaceIds || []).includes(s.id))));
    const body = $('moveDialogBody');
    body.innerHTML = `<div class="dlg-head"><h3 class="serif gold">Move Bill To…</h3><button class="xbtn" data-close="moveDialog">✕</button></div>` +
      (opts.length ? opts.map((s) => `<button class="seat-row" data-mv="${esc(s.id)}"><strong>${esc(s.name)}</strong><span class="small muted">${esc(s.type)}</span></button>`).join('') : '<div class="muted">No available tables/cabins.</div>');
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelectorAll('[data-mv]').forEach((b) => b.onclick = async () => {
      try {
        const res = await api('/api/pos/orders/transfer', { method: 'POST', body: JSON.stringify({ orderId: ord.id, targetSpaceId: b.dataset.mv }) });
        $('moveDialog').close();
        await loadBootstrap(true);
        openOrder(res.order);
        toast(`Moved to ${res.order.spaceName}`);
      } catch (e) { toast(e.message); }
    });
    $('moveDialog').showModal();
  }

  function openCustomerModal(title, initName, initPhone, onSave) {
    const body = $('tableDialogBody');
    body.innerHTML = `
      <form id="custQuickForm" class="dlg-body" style="padding:0;gap:10px">
        <div class="dlg-head">
          <h3 class="serif gold" style="margin:0">${esc(title)}</h3>
          <button type="button" class="xbtn" data-close="tableDialog">✕</button>
        </div>
        <label class="field">Customer Name<input id="cqName" type="text" placeholder="e.g. Guest Name" value="${esc(initName)}" autocomplete="off" /></label>
        <label class="field">Mobile Number<input id="cqPhone" type="tel" placeholder="+91 98XXXXXXXX" value="${esc(initPhone)}" autocomplete="off" /></label>
        <div class="dlg-foot">
          <button type="button" class="btn" data-close="tableDialog">Cancel</button>
          <button type="submit" class="btn btn-gold">Save Name &amp; Number</button>
        </div>
      </form>
    `;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#custQuickForm').onsubmit = async (e) => {
      e.preventDefault();
      try {
        await onSave(body.querySelector('#cqName').value.trim(), body.querySelector('#cqPhone').value.trim());
        $('tableDialog').close();
      } catch (err) { toast(err.message); }
    };
    if (!$('tableDialog').open) $('tableDialog').showModal();
    setTimeout(() => body.querySelector('#cqName')?.focus(), 40);
  }

  function buildWhatsAppReceiptUrl(phoneRaw, info) {
    const digits = String(phoneRaw || '').replace(/\D/g, '');
    const waNum = digits.length === 10 ? '91' + digits : (digits.length >= 11 ? digits : '');
    const s = state.settings || {};
    const lines = [
      `*${(s.name || 'RESTAURANT').toUpperCase()}*`,
      s.address ? s.address : '',
      s.phone ? `Ph: ${s.phone}` : '',
      `--------------------------`,
      `Bill: ${info.invoiceNo || 'EST'}  |  Area: ${info.spaceName || ''}`,
      info.customerName ? `Guest: ${info.customerName}` : '',
      `Date: ${new Date().toLocaleString('en-IN')}`,
      `--------------------------`,
      ...(info.items || []).map((i) => `${i.quantity}x ${i.name}${i.variantLabel && i.variantLabel !== 'Regular' ? ` (${i.variantLabel})` : ''} = ₹${(Number(i.unitPrice) * Number(i.quantity)).toFixed(2)}`),
      `--------------------------`,
      info.disc > 0 ? `Discount: -₹${Number(info.disc).toFixed(2)}` : '',
      info.gstApplied ? `GST: ₹${Number(info.gstAmt || 0).toFixed(2)}` : '',
      `*TOTAL: ₹${Number(info.grand).toFixed(2)}*`,
      `Payment: ${info.paymentMode || 'Cash'} (${info.paidStatus || 'PAID'})`,
      `--------------------------`,
      (s.receiptFooter || 'Thank you for dining with us!').replace(/\n/g, ' ')
    ].filter(Boolean).join('\n');
    return waNum ? `https://wa.me/${waNum}?text=${encodeURIComponent(lines)}` : `https://wa.me/?text=${encodeURIComponent(lines)}`;
  }

  // ==================== SETTLE DIALOG ====================
  async function openSettleDialog() {
    if (!draft.items.length) { toast('Add dishes first'); return; }
    await saveDraftOrder(true);
    let mode = 'Cash';
    let applyGstNow = draft.applyGst;
    let cashGiven = '';
    let waPhone = draft.custPhone || '';
    let spCash = '', spUpi = '0', spCard = '0';

    const draw = () => {
      const t = calcTotals(draft.items, draft.discVal, draft.discType, applyGstNow);
      if (cashGiven === '') cashGiven = String(Math.round(t.grand));
      if (spCash === '') spCash = String(Math.round(t.grand));
      const chg = Math.max(0, (Number(cashGiven) || 0) - t.grand);
      const upiUri = buildUpiUri(t.grand, currentAreaLabel());
      const body = $('settleDialogBody');
      body.innerHTML = `
        <div class="dlg-head"><h3 class="serif gold">Settle Bill</h3><button class="xbtn" data-close="settleDialog">✕</button></div>
        <div class="center serif gold-hi" style="font-size:36px">${inr(t.grand)}</div>
        <button class="info-strip" style="cursor:pointer;width:100%;color:var(--text)" id="stlGstBtn">
          <span>${applyGstNow ? `GST Included (+${inr(t.cgst + t.sgst, true)})` : 'No GST (0%)'}</span>
          <strong class="gold">${applyGstNow ? 'Remove GST' : 'Add GST'}</strong>
        </button>
        <div class="chips-row">${['Cash', 'UPI', 'Card', 'Split'].map((m) => `<button class="chip ${mode === m ? 'active' : ''}" style="flex:1;text-align:center" data-stl-m="${m}">${m}</button>`).join('')}</div>
        ${mode === 'Cash' ? `<label class="field">Cash Received (₹)<input id="stlCashIn" type="number" value="${esc(cashGiven)}"/></label><div class="split-line"><span class="muted">Change to Return</span><strong class="ok" style="font-size:18px" id="stlChg">${inr(chg)}</strong></div>` : ''}
        ${mode === 'UPI' ? (upiUri ? `<div class="center" style="background:#fff;padding:12px;border-radius:10px;width:fit-content;margin:0 auto">${window.BMQR.toSvg(upiUri, 190)}<div style="color:#222;font-weight:700;font-size:12px;margin-top:4px">${esc(state.settings.upiId)}</div></div>` : `<div class="warn center">Set UPI ID in Settings first.</div>`) : ''}
        ${mode === 'Split' ? `<div class="row-3"><label class="field">Cash<input id="spC" type="number" value="${esc(spCash)}"/></label><label class="field">UPI<input id="spU" type="number" value="${esc(spUpi)}"/></label><label class="field">Card<input id="spD" type="number" value="${esc(spCard)}"/></label></div>` : ''}
        <label class="field">WhatsApp Receipt Mobile (Optional)<input id="stlWaPhone" type="tel" placeholder="+91 98XXXXXXXX" value="${esc(waPhone)}"/></label>
        <button type="button" class="btn btn-block" id="stlWaSend" style="background:#25D366;color:#05210f;font-weight:800">📲 Settle &amp; Send WhatsApp Receipt</button>
        <div class="row-2">
          <button class="btn btn-ok btn-lg" id="stlNoPrint">Settle (No Print)</button>
          <button class="btn btn-gold btn-lg" id="stlAndPrint">Settle &amp; Print</button>
        </div>
      `;
      body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      body.querySelector('#stlGstBtn').onclick = () => { applyGstNow = !applyGstNow; draw(); };
      body.querySelectorAll('[data-stl-m]').forEach((b) => b.onclick = () => { mode = b.dataset.stlM; draw(); });
      body.querySelector('#stlCashIn')?.addEventListener('input', (e) => {
        cashGiven = e.target.value;
        const c = Math.max(0, (Number(cashGiven) || 0) - t.grand);
        body.querySelector('#stlChg').textContent = inr(c);
      });
      body.querySelector('#stlWaPhone')?.addEventListener('input', (e) => { waPhone = e.target.value; });
      body.querySelector('#spC')?.addEventListener('input', (e) => { spCash = e.target.value; });
      body.querySelector('#spU')?.addEventListener('input', (e) => { spUpi = e.target.value; });
      body.querySelector('#spD')?.addEventListener('input', (e) => { spCard = e.target.value; });

      const commit = async (printReceipt, sendWhatsapp = false) => {
        const snapshotItems = JSON.parse(JSON.stringify(draft.items));
        const res = await api('/api/pos/orders/settle', {
          method: 'POST',
          body: JSON.stringify({
            orderId: draft.orderId, paymentMode: mode,
            cashTendered: Number(cashGiven) || 0,
            cashPaid: Number(spCash) || 0, upiPaid: Number(spUpi) || 0, cardPaid: Number(spCard) || 0,
            discountValue: Number(draft.discVal) || 0, discountType: draft.discType, applyGst: applyGstNow,
            customerName: draft.custName, customerPhone: waPhone.trim() || draft.custPhone,
            staffName: draft.staffName || staffName || 'Counter', printReceipt
          })
        });
        if (sendWhatsapp) {
          const waUrl = buildWhatsAppReceiptUrl(waPhone || draft.custPhone, {
            invoiceNo: res.bill.invoiceNo,
            spaceName: res.bill.spaceName,
            customerName: res.bill.customerName,
            items: snapshotItems,
            disc: t.disc,
            gstApplied: applyGstNow,
            gstAmt: t.cgst + t.sgst,
            grand: res.bill.grandTotal,
            paymentMode: mode,
            paidStatus: 'PAID'
          });
          window.open(waUrl, '_blank');
        }
        $('settleDialog').close();
        resetDraft();
        await loadBootstrap(true);
        switchTab('floor');
        toast(sendWhatsapp ? `Settled ${res.bill.invoiceNo} · Opening WhatsApp` : printReceipt ? `Settled ${res.bill.invoiceNo} · Printed` : `Settled ${res.bill.invoiceNo} (No Print)`);
      };
      body.querySelector('#stlWaSend').onclick = () => commit(false, true);
      body.querySelector('#stlNoPrint').onclick = () => commit(false, false);
      body.querySelector('#stlAndPrint').onclick = () => commit(true, false);
    };
    draw();
    $('settleDialog').showModal();
  }

  // ==================== ON-SCREEN UPI QR ====================
  function openQrModal(initialAmt = 0, label = 'Counter Payment', editable = true) {
    let amtText = initialAmt > 0 ? String(Math.round(initialAmt)) : '';
    const draw = () => {
      const amt = Number(amtText) || 0;
      const uri = amt > 0 ? buildUpiUri(amt, label) : null;
      const body = $('qrDialogBody');
      body.innerHTML = `
        <div class="serif" style="font-size:20px;color:#111">${esc(state.settings.name.toUpperCase())}</div>
        <div class="small" style="color:#6b5a3c;font-weight:700">${esc(label)}</div>
        ${editable ? `<input id="qrAmtIn" type="number" placeholder="Enter Amount (₹)" value="${esc(amtText)}" style="max-width:240px;text-align:center;font-size:18px" />` : ''}
        ${amt > 0 ? `<div class="serif" style="font-size:32px;color:#111">${inr(amt, true)}</div>` : ''}
        ${uri ? window.BMQR.toSvg(uri, 240) + `<div style="font-weight:700;color:#222">${esc(state.settings.upiId)}</div><div class="small" style="color:#666">PhonePe · GPay · Paytm · BHIM</div>` : `<div class="small" style="color:#666;padding:30px 0">Enter an amount to display live UPI QR</div>`}
        <button class="btn btn-gold btn-block" data-close="qrDialog">Close</button>
      `;
      body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      body.querySelector('#qrAmtIn')?.addEventListener('input', (e) => {
        amtText = e.target.value;
        draw();
        const inp = body.querySelector('#qrAmtIn'); inp?.focus(); inp?.setSelectionRange(amtText.length, amtText.length);
      });
    };
    draw();
    $('qrDialog').showModal();
  }

  // ==================== CABINS (₹300/hr) ====================
  function renderCabins() {
    const cabins = state.spaces.filter((s) => s.type === 'cabin');
    const rate = Number(state.settings.cabinHourlyRate || 300);
    const activeBks = state.bookings.filter((b) => b.spaceId === cabinSel && b.date === cabinDate && (b.status === 'confirmed' || b.status === 'seated'));
    const bookedHalf = new Set();
    activeBks.forEach((b) => {
      const s = slotToMin(b.timeSlot), e = s + b.durationMinutes;
      for (let t = s; t < e; t += 30) bookedHalf.add(minToSlot(t));
    });
    const overlaps = (sm) => activeBks.some((b) => { const bs = slotToMin(b.timeSlot); return bs >= 0 && sm < bs + b.durationMinutes && sm + cabinDur > bs; });
    const isToday = cabinDate === state.todayIst;
    const nowMin = state.nowMinutesIst || 0;
    const fee = Math.round(rate * (cabinDur / 60));

    const el = $('tab-cabins');
    el.innerHTML = `<div class="two-col">
      <div class="card card-hi stack">
        <div class="serif gold" style="font-size:21px">Private Cabin Booking (₹${rate}/hr)</div>
        <div class="small muted">Indoor &amp; Outdoor tables are free walk-in seating and are excluded from bookings.</div>
        <div class="row-2">${cabins.map((c) => `<button class="mode-btn ${cabinSel === c.id ? 'active' : ''}" data-cab="${c.id}">${esc(c.name)} · ₹${rate}/hr</button>`).join('')}</div>
        <div class="row-2">
          <label class="field">Date<input id="cabDateIn" type="date" value="${esc(cabinDate)}"/></label>
          <label class="field">Duration<select id="cabDurSel">${[[30, '30 min'], [60, '1 hr'], [90, '1.5 hrs'], [120, '2 hrs'], [180, '3 hrs'], [240, '4 hrs']].map(([m, l]) => `<option value="${m}" ${cabinDur === m ? 'selected' : ''}>${l} · ₹${Math.round(rate * m / 60)}</option>`).join('')}</select></label>
        </div>
        <div class="small muted">Half-Hour Slots (Grey = Booked / Overlap / Passed)</div>
        <div class="slots-grid">${allHalfHourSlots().map((s) => {
          const sm = slotToMin(s), dis = (isToday && sm <= nowMin) || bookedHalf.has(s) || overlaps(sm);
          return `<button class="slot-btn ${cabinSlot === s && !dis ? 'active' : ''}" data-slot="${s}" ${dis ? 'disabled' : ''}>${fmtSlot12(s)}</button>`;
        }).join('')}</div>
        <div class="row-2"><input id="cabGuest" placeholder="Guest Name *"/><input id="cabPhone" placeholder="Mobile (Optional)"/></div>
        <div class="row-2"><input id="cabOcc" placeholder="Occasion (Birthday, Family…)"/><input id="cabPax" type="number" min="1" max="6" value="2" placeholder="Pax"/></div>
        <button id="cabBookBtn" class="btn btn-gold btn-lg">CONFIRM CABIN BOOKING · ${inr(fee)}</button>
      </div>
      <div class="card stack">
        <div class="serif gold" style="font-size:20px">All Reservations (${state.bookings.length})</div>
        <div class="stack">${state.bookings.length ? state.bookings.map((b) => `
          <div class="card" style="background:var(--bg-deep);padding:11px">
            <div class="split-line"><strong class="gold">${esc(b.spaceName)} · ${esc(b.id)}</strong><span class="badge badge-${esc(b.status)}">${esc(b.status)}</span></div>
            <div style="margin:4px 0;font-weight:600">${esc(b.date)} · ${fmtSlot12(b.timeSlot)} (${b.durationMinutes}m) · ${inr(b.bookingFee)}</div>
            <div class="small muted">${esc(b.customerName)} (${esc(b.customerPhone || '—')}) · ${b.guests} guests${b.staffName ? ` · By ${esc(b.staffName)}` : ''}</div>
            ${b.status === 'confirmed' ? `<div style="display:flex;gap:6px;margin-top:8px"><button class="btn btn-gold btn-sm" data-bk-seat="${esc(b.id)}">Seat Now (+Fee)</button><button class="btn btn-danger-outline btn-sm" data-bk-can="${esc(b.id)}">Cancel</button></div>` : ''}
          </div>`).join('') : `<div class="muted small">No cabin bookings yet.</div>`}</div>
      </div>
    </div>`;

    el.querySelectorAll('[data-cab]').forEach((b) => b.onclick = () => { cabinSel = b.dataset.cab; cabinSlot = ''; renderCabins(); });
    el.querySelector('#cabDateIn').onchange = (e) => { cabinDate = e.target.value; cabinSlot = ''; renderCabins(); };
    el.querySelector('#cabDurSel').onchange = (e) => { cabinDur = Number(e.target.value); cabinSlot = ''; renderCabins(); };
    el.querySelectorAll('[data-slot]').forEach((b) => b.onclick = () => { cabinSlot = b.dataset.slot; renderCabins(); });
    el.querySelector('#cabBookBtn').onclick = async () => {
      if (!cabinSlot) { toast('Pick a free half-hour slot'); return; }
      const name = el.querySelector('#cabGuest').value.trim();
      if (!name) { toast('Enter guest name'); return; }
      try {
        await api('/api/pos/bookings', { method: 'POST', body: JSON.stringify({ spaceId: cabinSel, customerName: name, customerPhone: el.querySelector('#cabPhone').value.trim(), date: cabinDate, timeSlot: cabinSlot, durationMinutes: cabinDur, guests: Number(el.querySelector('#cabPax').value) || 2, occasion: el.querySelector('#cabOcc').value.trim(), staffName }) });
        cabinSlot = ''; await loadBootstrap(true); toast('Cabin booked!');
      } catch (e) { toast(e.message); }
    };
    el.querySelectorAll('[data-bk-seat]').forEach((b) => b.onclick = async () => {
      const res = await api(`/api/pos/bookings/${b.dataset.bkSeat}/seat`, { method: 'POST' });
      await loadBootstrap(true); openOrder(res.order); toast('Seated with cabin fee added');
    });
    el.querySelectorAll('[data-bk-can]').forEach((b) => b.onclick = async () => {
      await api(`/api/pos/bookings/${b.dataset.bkCan}/cancel`, { method: 'POST' });
      await loadBootstrap(true); toast('Booking cancelled');
    });
  }

  // ==================== MONTHLY EXPENSES (EXACT CALENDAR MONTH) ====================
  function renderExpenses() {
    const ym = expMonthSel || state.todayIst.slice(0, 7);
    const [yy, mm] = ym.split('-').map(Number);
    const daysInMonth = new Date(yy, mm, 0).getDate();
    const monthLabel = new Intl.DateTimeFormat('en-IN', { month: 'long', year: 'numeric' }).format(new Date(yy, mm - 1, 1));
    const shiftYm = (delta) => {
      const d = new Date(yy, mm - 1 + delta, 1);
      return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`;
    };
    const days = Array.from({ length: daysInMonth }, (_, i) => {
      const dayNum = i + 1;
      const iso = `${ym}-${String(dayNum).padStart(2, '0')}`;
      const dt = new Date(yy, mm - 1, dayNum);
      const lbl = iso === state.todayIst ? 'Today' : new Intl.DateTimeFormat('en-IN', { day: '2-digit', month: 'short' }).format(dt);
      const wd = new Intl.DateTimeFormat('en-IN', { weekday: 'short' }).format(dt);
      return { iso, lbl, wd };
    });
    const inWin = state.expenses.filter((e) => (e.dateIso || '').startsWith(ym + '-'));
    const list = inWin.filter((e) => !expDateSel || e.dateIso === expDateSel).sort((a, b) => b.createdAtMs - a.createdAtMs);
    const todayExp = state.expenses.filter((e) => e.dateIso === state.todayIst).reduce((a, e) => a + e.amount, 0);
    const winExp = inWin.reduce((a, e) => a + e.amount, 0);
    const winSales = state.bills.filter((b) => b.status === 'paid' && istDateIso(b.settledAtMs).startsWith(ym + '-')).reduce((a, b) => a + b.grandTotal, 0);
    const selSales = state.bills.filter((b) => b.status === 'paid' && istDateIso(b.settledAtMs).startsWith(ym + '-') && (!expDateSel || istDateIso(b.settledAtMs) === expDateSel)).reduce((a, b) => a + b.grandTotal, 0);
    const selExp = list.reduce((a, e) => a + e.amount, 0);

    // Counter Opening / End-of-Day Balance (previous day's closing balance -> next day's expense cash!)
    const activeDay = expDateSel || state.todayIst;
    const cbMap = state.counterBalances || {};
    const prevKey = Object.keys(cbMap).filter((k) => k < activeDay).sort().pop() || '';
    const openingRec = prevKey ? cbMap[prevKey] : null;
    const openingAmt = openingRec ? Number(openingRec.closingBalance) || 0 : 0;
    const cashExpDay = state.expenses.filter((e) => e.dateIso === activeDay && e.paymentMode === 'Cash').reduce((a, e) => a + e.amount, 0);
    const remainingFromOpening = openingAmt - cashExpDay;
    const closingRec = cbMap[activeDay] || null;

    const el = $('tab-expense');
    el.innerHTML = `<div class="stack">
      <div class="card card-hi" style="border-color:var(--ok)">
        <div class="split-line">
          <div>
            <div class="serif ok" style="font-size:19px">Counter Cash Balance — ${esc(activeDay)}</div>
            <div class="small muted">End-of-day balance left in counter automatically carries over as next day's expense cash.</div>
          </div>
        </div>
        <div class="kpi-row" style="margin-top:8px">
          <div class="kpi"><div class="k-lbl">Opening Cash${openingRec ? ` (from ${esc(prevKey)})` : ''}</div><div class="k-val ok">${inr(openingAmt)}</div><div class="k-sub">${openingRec?.note ? esc(openingRec.note) : (openingRec ? 'Carried forward' : 'No previous day balance')}</div></div>
          <div class="kpi"><div class="k-lbl">Cash Expenses (${esc(activeDay)})</div><div class="k-val warn">${inr(cashExpDay)}</div><div class="k-sub">Paid from counter cash</div></div>
          <div class="kpi"><div class="k-lbl">Left for Expenses</div><div class="k-val ${remainingFromOpening >= 0 ? 'gold-hi' : 'danger'}">${inr(remainingFromOpening)}</div><div class="k-sub">Opening − Cash Exp</div></div>
          <div class="kpi"><div class="k-lbl">Saved End-of-Day</div><div class="k-val info">${closingRec ? inr(closingRec.closingBalance) : 'Not set'}</div><div class="k-sub">${closingRec ? `By ${esc(closingRec.staffName || 'Staff')}` : 'Record below before closing'}</div></div>
        </div>
        <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:end;margin-top:10px">
          <label class="field" style="width:180px">End-of-Day Cash Left (₹)<input id="cbAmtIn" type="number" min="0" step="1" value="${closingRec ? esc(closingRec.closingBalance) : ''}" placeholder="e.g. 2500"/></label>
          <label class="field" style="flex:1;min-width:180px">Note (Optional)<input id="cbNoteIn" type="text" value="${closingRec ? esc(closingRec.note || '') : ''}" placeholder="e.g. Left for milk, sabzi &amp; gas"/></label>
          <button class="btn btn-ok" id="cbSaveBtn" style="height:40px">Save Closing Balance</button>
        </div>
      </div>

      <div class="card card-hi">
        <div class="split-line">
          <div>
            <div class="serif gold" style="font-size:21px">Monthly Expense Register — ${esc(monthLabel)} (${daysInMonth} Days)</div>
            <div class="small muted">Exact calendar month · Synced across Counter PC &amp; Wi-Fi phones</div>
          </div>
          <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">
            <button class="btn btn-sm" id="expPrevM">‹ Prev</button>
            <button class="btn btn-sm" id="expNextM">Next ›</button>
            <a class="btn btn-sm" style="text-decoration:none" href="/api/pos/expenses/csv?month=${encodeURIComponent(ym)}&date=${encodeURIComponent(expDateSel)}">Export CSV</a>
            <button class="btn btn-gold btn-sm" id="expAddOpenBtn">+ Add Expense</button>
          </div>
        </div>
        <div class="kpi-row" style="margin-top:10px">
          <div class="kpi"><div class="k-lbl">Today Expenses</div><div class="k-val warn">${inr(todayExp)}</div></div>
          <div class="kpi"><div class="k-lbl">${esc(monthLabel)} Expenses</div><div class="k-val danger">${inr(winExp)}</div><div class="k-sub">${inWin.length} entries</div></div>
          <div class="kpi"><div class="k-lbl">${esc(monthLabel)} Net Profit</div><div class="k-val ${winSales - winExp >= 0 ? 'ok' : 'danger'}">${inr(winSales - winExp)}</div><div class="k-sub">Sales ${inr(winSales)} − Exp</div></div>
          <div class="kpi"><div class="k-lbl">Selected View</div><div class="k-val">${inr(selSales - selExp)}</div><div class="k-sub">Sales ${inr(selSales)} · Exp ${inr(selExp)}</div></div>
        </div>
        <div class="day-strip">
          <button class="day-chip ${expDateSel === '' ? 'active' : ''}" data-ed=""><div class="d-lbl">ALL ${daysInMonth} DAYS</div><div class="d-amt">${inr(winExp)}</div><div class="d-sub">${inWin.length} entries</div></button>
          ${days.map((d) => {
            const de = inWin.filter((e) => e.dateIso === d.iso);
            return `<button class="day-chip ${expDateSel === d.iso ? 'active' : ''}" data-ed="${d.iso}"><div class="d-lbl">${d.lbl}</div><div class="d-amt">${inr(de.reduce((a, x) => a + x.amount, 0))}</div><div class="d-sub">${d.wd} · ${de.length}</div></button>`;
          }).join('')}
        </div>
      </div>
      <div class="data-table-wrap"><table class="data-table"><thead><tr><th>Date &amp; Time</th><th>Category</th><th>Title / Note</th><th>Mode</th><th>Added By (Device)</th><th class="num">Amount</th><th></th></tr></thead><tbody>
        ${list.length ? list.map((ex) => `<tr>
          <td>${esc(ex.dateIso)}<div class="small muted">${istTimeShort(ex.createdAtMs)}</div></td>
          <td><span class="badge badge-warn">${esc(ex.category)}</span></td>
          <td><strong>${esc(ex.title)}</strong>${ex.note ? `<div class="small muted">${esc(ex.note)}</div>` : ''}</td>
          <td>${esc(ex.paymentMode)}</td>
          <td><span class="by-pill">${esc(ex.staffName || 'Staff')}${ex.deviceName ? ` (${esc(ex.deviceName)})` : ''}</span></td>
          <td class="num gold-hi"><strong>${inr(ex.amount, true)}</strong></td>
          <td class="num">${isAdmin ? `<button class="btn btn-danger-outline btn-sm" data-exp-del="${esc(ex.id)}">Delete</button>` : `<span class="small muted">🔒</span>`}</td>
        </tr>`).join('') : `<tr><td colspan="7" class="center muted" style="padding:24px">No expenses recorded for this selection.</td></tr>`}
      </tbody></table></div>
    </div>`;

    el.querySelector('#cbSaveBtn')?.addEventListener('click', async () => {
      const amt = Number(el.querySelector('#cbAmtIn').value);
      if (isNaN(amt) || amt < 0) { toast('Enter a valid non-negative balance'); return; }
      const note = el.querySelector('#cbNoteIn').value.trim();
      try {
        await api('/api/pos/counter-balance', {
          method: 'POST',
          body: JSON.stringify({ dateIso: activeDay, closingBalance: amt, note, staffName })
        });
        await loadBootstrap(true);
        toast(`Saved counter closing balance ${inr(amt)} for ${activeDay}`);
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#expPrevM')?.addEventListener('click', () => { expMonthSel = shiftYm(-1); expDateSel = ''; renderExpenses(); });
    el.querySelector('#expNextM')?.addEventListener('click', () => { expMonthSel = shiftYm(1); expDateSel = ''; renderExpenses(); });
    el.querySelectorAll('[data-ed]').forEach((b) => b.onclick = () => { expDateSel = b.dataset.ed; renderExpenses(); });
    el.querySelector('#expAddOpenBtn').onclick = openExpenseDialog;
    el.querySelectorAll('[data-exp-del]').forEach((b) => b.onclick = async () => {
      if (!confirm('Delete this expense entry?')) return;
      await api(`/api/pos/expenses/${b.dataset.expDel}`, { method: 'DELETE' });
      await loadBootstrap(true); toast('Expense deleted');
    });
  }

  function openExpenseDialog() {
    $('expDate').value = expDateSel || state.todayIst;
    $('expTitle').value = ''; $('expAmount').value = ''; $('expNote').value = '';
    const drawChips = () => {
      $('expCatChips').innerHTML = EXP_CATS.map((c) => `<button type="button" class="chip ${expCatPick === c ? 'active' : ''}" data-ec="${esc(c)}">${esc(c)}</button>`).join('');
      $('expCatChips').querySelectorAll('[data-ec]').forEach((b) => b.onclick = () => { expCatPick = b.dataset.ec; drawChips(); });
      $('expModeChips').innerHTML = ['Cash', 'UPI', 'Card'].map((m) => `<button type="button" class="chip ${expModePick === m ? 'active' : ''}" data-em="${m}">${m}</button>`).join('');
      $('expModeChips').querySelectorAll('[data-em]').forEach((b) => b.onclick = () => { expModePick = b.dataset.em; drawChips(); });
    };
    drawChips();
    $('expenseDialog').showModal();
  }

  // ==================== MONTHLY STAFF ATTENDANCE & CASH ADVANCES ====================
  const ATT_CYCLE = ['', 'P', 'H', 'A', 'L'];

  function getStaffMonthMeta() {
    const ym = staffMonth || (state.todayIst || '2026-12-24').slice(0, 7);
    const [y, m] = ym.split('-').map(Number);
    const daysInMonth = new Date(y, m, 0).getDate();
    const label = new Date(y, m - 1, 1).toLocaleString('en-IN', { month: 'long', year: 'numeric' });
    const basis = staffBasis === '30' ? 30 : daysInMonth;
    return { ym, y, m, daysInMonth, label, basis };
  }

  function computeStaffMonth(st, meta) {
    const att = state.attendance || {};
    let P = 0, H = 0, A = 0, L = 0;
    for (let d = 1; d <= meta.daysInMonth; d++) {
      const code = att[`${st.id}|${meta.ym}-${String(d).padStart(2, '0')}`] || '';
      if (code === 'P') P++; else if (code === 'H') H++; else if (code === 'A') A++; else if (code === 'L') L++;
    }
    const paidDays = P + L + H * 0.5;
    const dailyRate = (Number(st.monthlySalary) || 0) / meta.basis;
    const earned = Math.round(dailyRate * paidDays);
    const entries = (state.staffAdvances || []).filter((e) => e.staffId === st.id && (e.dateIso || '').startsWith(meta.ym));
    const drawn = entries.filter((e) => e.type !== 'Bonus').reduce((a, e) => a + (Number(e.amount) || 0), 0);
    const bonus = entries.filter((e) => e.type === 'Bonus').reduce((a, e) => a + (Number(e.amount) || 0), 0);
    return { P, H, A, L, paidDays, dailyRate, earned, drawn, bonus, net: earned + bonus - drawn };
  }

  function renderStaffAttendance() {
    const staffList = state.staff || [];
    const att = state.attendance || {};
    const advAll = state.staffAdvances || [];
    const today = state.todayIst;
    const meta = getStaffMonthMeta();
    const calcs = staffList.map((s) => ({ s, c: computeStaffMonth(s, meta) }));

    const totalEarned = calcs.reduce((a, x) => a + x.c.earned + x.c.bonus, 0);
    const totalDrawn = calcs.reduce((a, x) => a + x.c.drawn, 0);
    const totalNet = totalEarned - totalDrawn;
    const presentToday = staffList.filter((s) => ['P', 'H'].includes(att[`${s.id}|${today}`] || '')).length;

    const advFiltered = advAll
      .filter((e) => (e.dateIso || '').startsWith(meta.ym))
      .filter((e) => staffAdvFilter === 'all' || e.staffId === staffAdvFilter)
      .sort((a, b) => (b.dateIso || '').localeCompare(a.dateIso || '') || b.createdAtMs - a.createdAtMs);

    let thead = `<thead><tr><th class="att-col-staff">Staff Member</th>`;
    for (let d = 1; d <= meta.daysInMonth; d++) {
      const dt = `${meta.ym}-${String(d).padStart(2, '0')}`;
      const wd = new Date(meta.y, meta.m - 1, d).toLocaleString('en-IN', { weekday: 'narrow' });
      thead += `<th class="${dt === today ? 'att-col-today' : ''}"><div>${d}</div><div class="small" style="opacity:0.65;font-size:9.5px">${wd}</div></th>`;
    }
    thead += `<th class="att-col-sum">P / H / A</th></tr></thead>`;

    const tbody = `<tbody>${calcs.length ? calcs.map(({ s, c }) => {
      let row = `<tr><td class="att-col-staff"><strong>${esc(s.name)}</strong><div class="small muted">${esc(s.role)} · ${inr(s.monthlySalary)}/mo</div></td>`;
      for (let d = 1; d <= meta.daysInMonth; d++) {
        const dt = `${meta.ym}-${String(d).padStart(2, '0')}`;
        const key = `${s.id}|${dt}`;
        const val = att[key] || '';
        row += `<td><button class="att-btn ${val ? 'st-' + val : ''} ${dt === today ? 'today' : ''}" data-att-sid="${esc(s.id)}" data-att-dt="${dt}" data-att-cur="${val}" title="${esc(s.name)} · ${dt}">${val || '·'}</button></td>`;
      }
      row += `<td class="att-col-sum"><span class="ok"><strong>${c.P}</strong></span> / <span class="warn"><strong>${c.H}</strong></span> / <span class="danger"><strong>${c.A}</strong></span></td></tr>`;
      return row;
    }).join('') : `<tr><td colspan="${meta.daysInMonth + 2}" class="center muted" style="padding:26px">No staff members added yet. Sign in as Admin and click <strong>+ Add Staff</strong> to start tracking monthly attendance &amp; cash advances.</td></tr>`}</tbody>`;

    const el = $('tab-staff');
    el.innerHTML = `<div class="stack">
      <div class="card card-hi stack">
        <div class="split-line">
          <div>
            <div class="serif gold" style="font-size:21px">Staff Attendance &amp; Cash Advances Register</div>
            <div class="small muted">Click any day cell to cycle <strong>P → H → A → L → blank</strong>. Cash Advances &amp; Expenses auto-sync to the Daily Expense Register!</div>
          </div>
          <div style="display:flex;gap:7px;flex-wrap:wrap;align-items:center">
            <input id="stMonthIn" type="month" value="${esc(meta.ym)}" style="width:auto;padding:7px 9px" />
            <select id="stBasisSel" style="width:auto;padding:7px 9px">
              <option value="month" ${staffBasis !== '30' ? 'selected' : ''}>Rate: Calendar Days (${meta.daysInMonth})</option>
              <option value="30" ${staffBasis === '30' ? 'selected' : ''}>Rate: Fixed 30 Days</option>
            </select>
            <button class="btn btn-sm" id="stMarkAllBtn" ${staffList.length ? '' : 'disabled'}>Mark All Present Today</button>
            <button class="btn btn-gold btn-sm" id="stAddCashBtn" ${staffList.length ? '' : 'disabled'}>+ Cash / Expense</button>
            <a class="btn btn-sm" style="text-decoration:none" href="/api/pos/attendance/csv?month=${encodeURIComponent(meta.ym)}&basis=${encodeURIComponent(staffBasis)}">Export CSV</a>
          </div>
        </div>
        <div class="kpi-row">
          <div class="kpi"><div class="k-lbl">Total Staff</div><div class="k-val">${staffList.length}</div><div class="k-sub">${presentToday}/${staffList.length} marked today (${today.slice(5)})</div></div>
          <div class="kpi"><div class="k-lbl">Earned + Bonus</div><div class="k-val ok">${inr(totalEarned)}</div><div class="k-sub">${meta.basis}-day salary basis</div></div>
          <div class="kpi"><div class="k-lbl">Cash / Expenses Taken</div><div class="k-val warn">${inr(totalDrawn)}</div><div class="k-sub">Deducted &amp; logged in Daily Expenses</div></div>
          <div class="kpi"><div class="k-lbl">Net Payable</div><div class="k-val gold-hi">${inr(totalNet)}</div><div class="k-sub">Remaining salary balance (${meta.label})</div></div>
        </div>
      </div>

      <div class="card stack" style="padding:10px">
        <div class="split-line" style="padding:0 4px">
          <strong class="gold">Monthly Sheet · ${esc(meta.label)} (${meta.daysInMonth} days)</strong>
          <div style="display:flex;gap:12px;flex-wrap:wrap" class="small muted">
            <span style="display:flex;align-items:center;gap:4px"><span class="att-legend-dot st-P">P</span> Present</span>
            <span style="display:flex;align-items:center;gap:4px"><span class="att-legend-dot st-H">H</span> Half (0.5)</span>
            <span style="display:flex;align-items:center;gap:4px"><span class="att-legend-dot st-A">A</span> Absent</span>
            <span style="display:flex;align-items:center;gap:4px"><span class="att-legend-dot st-L">L</span> Paid Leave</span>
          </div>
        </div>
        <div class="att-wrap"><table class="att-table">${thead}${tbody}</table></div>
      </div>

      <div class="two-col">
        <div class="card stack">
          <div class="split-line">
            <div class="serif gold" style="font-size:19px">Monthly Settlement Summary</div>
            ${isAdmin ? `<button class="btn btn-gold btn-sm" id="stAddStaffBtn">+ Add Staff</button>` : `<span class="small muted">🔒 Admin adds/edits staff</span>`}
          </div>
          <div class="data-table-wrap"><table class="data-table"><thead><tr><th>Staff</th><th class="num">Paid</th><th class="num">Earned</th><th class="num">Bonus</th><th class="num">Taken</th><th class="num">Net</th><th></th></tr></thead><tbody>
            ${calcs.length ? calcs.map(({ s, c }) => `<tr>
              <td><strong>${esc(s.name)}</strong><div class="small muted">${esc(s.role)} · ${inr(c.dailyRate)}/d</div></td>
              <td class="num">${c.paidDays}</td>
              <td class="num">${inr(c.earned)}</td>
              <td class="num ok">${c.bonus ? '+' + inr(c.bonus) : '—'}</td>
              <td class="num warn">${c.drawn ? '−' + inr(c.drawn) : '—'}</td>
              <td class="num ${c.net >= 0 ? 'gold-hi' : 'danger'}"><strong>${inr(c.net)}</strong></td>
              <td class="num">${isAdmin ? `<button class="btn btn-sm btn-outline-gold" data-st-edit="${esc(s.id)}">Edit</button>` : ''}</td>
            </tr>`).join('') : `<tr><td colspan="7" class="center muted" style="padding:18px">No staff members yet.</td></tr>`}
          </tbody></table></div>
        </div>

        <div class="card stack">
          <div class="split-line">
            <div class="serif gold" style="font-size:19px">Cash Taken &amp; Staff Expenses</div>
            <select id="stAdvFilterSel" style="width:auto;padding:5px 9px">
              <option value="all">All Staff</option>
              ${staffList.map((s) => `<option value="${esc(s.id)}" ${staffAdvFilter === s.id ? 'selected' : ''}>${esc(s.name)}</option>`).join('')}
            </select>
          </div>
          <div class="card" style="padding:0;background:var(--bg-deep);max-height:360px;overflow-y:auto">
            ${advFiltered.length ? advFiltered.map((ad) => {
              const bCls = ad.type === 'Bonus' ? 'badge-free' : ad.type === 'Advance' ? 'badge-warn' : 'badge-info';
              return `<div class="adv-row">
                <div style="min-width:0">
                  <div style="display:flex;gap:6px;align-items:center;flex-wrap:wrap">
                    <strong>${esc(ad.staffName)}</strong>
                    <span class="badge ${bCls}">${esc(ad.type)}</span>
                    <span class="small muted">${esc(ad.paymentMode)}</span>
                  </div>
                  <div class="small muted">${esc(ad.dateIso)}${ad.note ? ` · ${esc(ad.note)}` : ''}${ad.recordedBy ? ` · by ${esc(ad.recordedBy)}` : ''}</div>
                </div>
                <div style="display:flex;gap:8px;align-items:center;flex-shrink:0">
                  <strong class="${ad.type === 'Bonus' ? 'ok' : 'warn'}">${ad.type === 'Bonus' ? '+' : '−'}${inr(ad.amount)}</strong>
                  ${isAdmin ? `<button class="btn btn-sm btn-danger-outline" data-adv-del="${esc(ad.id)}">Del</button>` : ''}
                </div>
              </div>`;
            }).join('') : `<div class="center muted small" style="padding:22px">No cash advances or staff expenses logged in ${esc(meta.label)}.</div>`}
          </div>
        </div>
      </div>
    </div>`;

    el.querySelector('#stMonthIn').onchange = (e) => { staffMonth = e.target.value; renderStaffAttendance(); };
    el.querySelector('#stBasisSel').onchange = (e) => { staffBasis = e.target.value; renderStaffAttendance(); };
    el.querySelector('#stAdvFilterSel').onchange = (e) => { staffAdvFilter = e.target.value; renderStaffAttendance(); };
    el.querySelector('#stAddStaffBtn')?.addEventListener('click', () => openStaffEditDialog(null));
    el.querySelectorAll('[data-st-edit]').forEach((b) => b.onclick = () => openStaffEditDialog(b.dataset.stEdit));
    el.querySelector('#stAddCashBtn')?.addEventListener('click', () => openStaffCashDialog());
    el.querySelector('#stMarkAllBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/pos/attendance/mark-all', { method: 'POST', body: JSON.stringify({ dateIso: today, status: 'P' }) });
        await loadBootstrap(true);
        toast(`Marked ${res.count} staff Present for ${today}`);
      } catch (e) { toast(e.message); }
    });
    el.querySelectorAll('[data-att-sid]').forEach((b) => b.onclick = async () => {
      const cur = b.dataset.attCur || '';
      const next = ATT_CYCLE[(ATT_CYCLE.indexOf(cur) + 1) % ATT_CYCLE.length];
      try {
        await api('/api/pos/attendance/mark', { method: 'POST', body: JSON.stringify({ staffId: b.dataset.attSid, dateIso: b.dataset.attDt, status: next }) });
        const key = `${b.dataset.attSid}|${b.dataset.attDt}`;
        if (!next) delete state.attendance[key]; else state.attendance[key] = next;
        renderStaffAttendance();
      } catch (e) { toast(e.message); }
    });
    el.querySelectorAll('[data-adv-del]').forEach((b) => b.onclick = async () => {
      if (!confirm('Delete this staff entry (and its linked Daily Expense if any)?')) return;
      try {
        await api(`/api/pos/staff-advances/${b.dataset.advDel}`, { method: 'DELETE' });
        await loadBootstrap(true);
        toast('Entry deleted');
      } catch (e) { toast(e.message); }
    });
  }

  function openStaffEditDialog(staffId = null) {
    const st = staffId ? (state.staff || []).find((s) => s.id === staffId) : null;
    const body = $('staffEditBody');
    body.innerHTML = `
      <form id="staffEditForm" class="stack">
        <div class="dlg-head"><h3 class="serif gold">${st ? 'Edit Staff Member' : 'Add Staff Member'}</h3><button type="button" class="xbtn" data-close="staffEditDialog">✕</button></div>
        <div class="row-2">
          <label class="field">Name *<input id="sfName" required value="${esc(st?.name || '')}" placeholder="e.g. Manoj Kumar"/></label>
          <label class="field">Role<input id="sfRole" value="${esc(st?.role || 'Waiter')}" placeholder="Chef / Waiter / Helper"/></label>
        </div>
        <div class="row-2">
          <label class="field">Monthly Salary (₹) *<input id="sfSal" type="number" min="0" required value="${esc(st?.monthlySalary ?? 9000)}"/></label>
          <label class="field">Phone (Optional)<input id="sfPhone" type="tel" value="${esc(st?.phone || '')}" placeholder="10-digit mobile"/></label>
        </div>
        <label class="check-row"><input id="sfActive" type="checkbox" ${st ? (st.active ? 'checked' : '') : 'checked'}/> Active (include in Mark All Present)</label>
        <div class="dlg-foot" style="justify-content:space-between">
          <div>${st ? `<button type="button" class="btn btn-danger-outline" id="sfDelBtn">Delete</button>` : ''}</div>
          <div style="display:flex;gap:8px">
            <button type="button" class="btn" data-close="staffEditDialog">Cancel</button>
            <button type="submit" class="btn btn-gold">${st ? 'Save Staff' : 'Add Staff'}</button>
          </div>
        </div>
      </form>`;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#sfDelBtn')?.addEventListener('click', async () => {
      if (!confirm(`Remove ${st.name} from staff list?`)) return;
      try {
        await api(`/api/pos/staff/${st.id}`, { method: 'DELETE' });
        $('staffEditDialog').close();
        await loadBootstrap(true);
        toast('Staff removed');
      } catch (e) { toast(e.message); }
    });
    body.querySelector('#staffEditForm').onsubmit = async (e) => {
      e.preventDefault();
      const payload = {
        name: body.querySelector('#sfName').value.trim(),
        role: body.querySelector('#sfRole').value.trim() || 'Staff',
        monthlySalary: Number(body.querySelector('#sfSal').value) || 0,
        phone: body.querySelector('#sfPhone').value.trim(),
        active: body.querySelector('#sfActive').checked
      };
      try {
        if (st) await api(`/api/pos/staff/${st.id}`, { method: 'PUT', body: JSON.stringify(payload) });
        else await api('/api/pos/staff', { method: 'POST', body: JSON.stringify(payload) });
        $('staffEditDialog').close();
        await loadBootstrap(true);
        toast(st ? `Updated ${payload.name}` : `Added ${payload.name}`);
      } catch (err) { toast(err.message); }
    };
    $('staffEditDialog').showModal();
  }

  function openStaffCashDialog() {
    const staffList = state.staff || [];
    if (!staffList.length) { toast('Add a staff member first'); return; }
    const body = $('staffCashBody');
    body.innerHTML = `
      <form id="staffCashForm" class="stack">
        <div class="dlg-head"><h3 class="serif gold">Log Cash / Expense in Staff Name</h3><button type="button" class="xbtn" data-close="staffCashDialog">✕</button></div>
        <div class="small muted">Advances &amp; Expenses are <strong>automatically deducted from net salary</strong> AND mirrored into the <strong>Daily Expense Register</strong>.</div>
        <div class="row-2">
          <label class="field">Staff Member *<select id="scStaff">${staffList.map((s) => `<option value="${esc(s.id)}">${esc(s.name)} (${esc(s.role)})</option>`).join('')}</select></label>
          <label class="field">Entry Type<select id="scType"><option value="Advance">Cash Advance</option><option value="Expense">Expense in Name</option><option value="Bonus">Bonus / Overtime (+)</option></select></label>
        </div>
        <div class="row-2">
          <label class="field">Amount (₹) *<input id="scAmt" type="number" min="1" step="1" required placeholder="e.g. 500"/></label>
          <label class="field">Payment Mode<select id="scMode"><option>Cash</option><option>UPI</option><option>Card</option></select></label>
        </div>
        <label class="field">Date *<input id="scDate" type="date" required value="${esc(state.todayIst)}"/></label>
        <label class="field">Reason / Note<input id="scNote" type="text" placeholder="e.g. Home advance, petrol, medicine"/></label>
        <div class="dlg-foot">
          <button type="button" class="btn" data-close="staffCashDialog">Cancel</button>
          <button type="submit" class="btn btn-gold">Save Entry</button>
        </div>
      </form>`;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#staffCashForm').onsubmit = async (e) => {
      e.preventDefault();
      try {
        await api('/api/pos/staff-advances', {
          method: 'POST',
          body: JSON.stringify({
            staffId: body.querySelector('#scStaff').value,
            type: body.querySelector('#scType').value,
            amount: Number(body.querySelector('#scAmt').value) || 0,
            paymentMode: body.querySelector('#scMode').value,
            dateIso: body.querySelector('#scDate').value,
            note: body.querySelector('#scNote').value.trim(),
            staffName: staffName || 'Counter'
          })
        });
        $('staffCashDialog').close();
        await loadBootstrap(true);
        toast('Logged staff entry (synced to Daily Expenses)');
      } catch (err) { toast(err.message); }
    };
    $('staffCashDialog').showModal();
  }

  // ==================== LEDGER (ALL · CURRENT MONTH PICKER · LAST 5 DAYS) ====================
  function openLedgerMonthPicker() {
    const monthNames = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
    const curYm = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit' }).format(new Date()).slice(0, 7);
    let pickYear = Number((ledMonthSel || curYm).slice(0, 4)) || ledYearSel;
    let pickMonth = Number((ledMonthSel || curYm).slice(5, 7)) || 1;
    const body = $('tableDialogBody');
    const draw = () => {
      body.innerHTML = `
        <div class="dlg-head">
          <h3 class="serif gold" style="margin:0">Select Month &amp; Year</h3>
          <button type="button" class="xbtn" data-close="tableDialog">✕</button>
        </div>
        <div class="split-line" style="justify-content:center;gap:14px">
          <button type="button" class="btn btn-sm" id="lmpPrevYr">‹ ${pickYear - 1}</button>
          <strong class="serif gold-hi" style="font-size:22px;min-width:68px;text-align:center">${pickYear}</strong>
          <button type="button" class="btn btn-sm" id="lmpNextYr">${pickYear + 1} ›</button>
        </div>
        <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:6px">
          ${monthNames.map((mn, i) => {
            const mNum = i + 1;
            const active = mNum === pickMonth;
            return `<button type="button" class="btn btn-sm ${active ? 'btn-gold' : ''}" data-lmp-m="${mNum}">${mn}</button>`;
          }).join('')}
        </div>
        <div class="dlg-foot" style="justify-content:space-between">
          <button type="button" class="btn btn-info btn-sm" id="lmpThisMo">Current Month</button>
          <div style="display:flex;gap:8px">
            <button type="button" class="btn" data-close="tableDialog">Cancel</button>
            <button type="button" class="btn btn-gold" id="lmpApply">Show ${monthNames[pickMonth - 1]} ${pickYear}</button>
          </div>
        </div>
      `;
      body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      body.querySelector('#lmpPrevYr').onclick = () => { pickYear -= 1; draw(); };
      body.querySelector('#lmpNextYr').onclick = () => { pickYear += 1; draw(); };
      body.querySelectorAll('[data-lmp-m]').forEach((b) => b.onclick = () => { pickMonth = Number(b.dataset.lmpM); draw(); });
      body.querySelector('#lmpThisMo').onclick = () => {
        ledYearSel = Number(curYm.slice(0, 4));
        ledMonthSel = curYm;
        ledDateSel = '';
        ledScope = 'month';
        $('tableDialog').close();
        renderLedger();
      };
      body.querySelector('#lmpApply').onclick = () => {
        ledYearSel = pickYear;
        ledMonthSel = `${pickYear}-${String(pickMonth).padStart(2, '0')}`;
        ledDateSel = '';
        ledScope = 'month';
        $('tableDialog').close();
        renderLedger();
      };
    };
    draw();
    if (!$('tableDialog').open) $('tableDialog').showModal();
  }

  function last5DaysIst() {
    const out = [];
    const now = new Date();
    const fmtIso = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit', day: '2-digit' });
    const fmtLbl = new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short' });
    const fmtWd = new Intl.DateTimeFormat('en-IN', { timeZone: 'Asia/Kolkata', weekday: 'short' });
    for (let i = 0; i < 5; i++) {
      const d = new Date(now.getTime() - i * 86400000);
      const iso = fmtIso.format(d);
      const label = i === 0 ? 'Today' : (i === 1 ? 'Yesterday' : fmtLbl.format(d));
      out.push({ iso, label, wd: fmtWd.format(d) });
    }
    return out;
  }

  function renderLedger() {
    const monthNames = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
    const curYm = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Kolkata', year: 'numeric', month: '2-digit' }).format(new Date()).slice(0, 7);
    if (!ledMonthSel) ledMonthSel = curYm;
    const activeY = Number(ledMonthSel.slice(0, 4)) || ledYearSel;
    const activeM = Number(ledMonthSel.slice(5, 7)) || 1;
    const activeMonthLbl = `${monthNames[activeM - 1]} ${activeY}`;
    const daysInActiveM = new Date(activeY, activeM, 0).getDate();

    const allSorted = [...state.bills].sort((a, b) => a.billNumber - b.billNumber);
    const staffOpts = [...new Set(allSorted.map((b) => b.staffName).filter(Boolean))].sort();
    const term = ledSearch.trim().toLowerCase();

    const last5 = last5DaysIst();
    const allPaidNet = allSorted.filter((b) => b.status === 'paid').reduce((a, b) => a + b.grandTotal, 0);
    const monthBills = allSorted.filter((b) => istDateIso(b.settledAtMs).startsWith(ledMonthSel + '-'));
    const monthPaidNet = monthBills.filter((b) => b.status === 'paid').reduce((a, b) => a + b.grandTotal, 0);

    const filtered = allSorted.filter((b) => {
      const iso = istDateIso(b.settledAtMs);
      if (ledScope === 'date' && ledDateSel && iso !== ledDateSel) return false;
      if (ledScope === 'month' && !iso.startsWith(ledMonthSel + '-')) return false;
      if (ledMode !== 'all' && b.paymentMode !== ledMode) return false;
      if (ledStaff !== 'all' && b.staffName !== ledStaff) return false;
      if (term) {
        const hay = `${b.invoiceNo} ${b.billNumber} ${b.customerPhone} ${b.customerName} ${b.spaceName} ${b.staffName} ${b.deviceName}`.toLowerCase();
        if (!hay.includes(term)) return false;
      }
      return true;
    });

    let run = 0;
    const rowsAsc = filtered.map((b) => {
      const paid = b.status === 'paid';
      if (paid) run += b.grandTotal;
      return { b, run };
    });
    const rows = ledAsc ? rowsAsc : [...rowsAsc].reverse();
    const paidRows = filtered.filter((b) => b.status === 'paid');
    const cashTot = paidRows.reduce((a, b) => a + (b.paymentMode === 'Split' ? b.cashPaid : b.paymentMode === 'Cash' ? b.grandTotal : 0), 0);
    const upiTot = paidRows.reduce((a, b) => a + (b.paymentMode === 'Split' ? b.upiPaid : b.paymentMode === 'UPI' ? b.grandTotal : 0), 0);
    const csvUrl = `/api/pos/ledger/csv?year=${ledScope === 'all' ? '' : activeY}&month=${encodeURIComponent(ledScope === 'month' ? ledMonthSel : '')}&date=${encodeURIComponent(ledScope === 'date' ? ledDateSel : '')}`;

    const el = $('tab-ledger');
    el.innerHTML = `<div class="stack">
      <div class="card card-hi stack">
        <div class="split-line">
          <div>
            <div class="serif gold" style="font-size:21px">Bill Ledger — ${ledScope === 'all' ? 'All Time' : ledScope === 'date' ? esc(ledDateSel) : `${activeMonthLbl} (${daysInActiveM} Days)`}</div>
            <div class="small muted">Tap <strong>${activeMonthLbl} ▾</strong> to pick any month &amp; year, or select one of the last 5 days</div>
          </div>
          <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">
            <input id="ledDatePick" type="date" value="${esc(ledScope === 'date' ? ledDateSel : '')}" style="width:auto;padding:6px 8px" title="Jump to any exact date" />
            <a class="btn btn-gold btn-sm" style="text-decoration:none" href="${csvUrl}">Export CSV</a>
          </div>
        </div>
        <div class="day-strip">
          <button class="day-chip ${ledScope === 'all' ? 'active' : ''}" id="ledAllChip"><div class="d-lbl">ALL</div><div class="d-amt">${inr(allPaidNet)}</div><div class="d-sub">${allSorted.length} bills</div></button>
          <button class="day-chip ${ledScope === 'month' ? 'active' : ''}" id="ledCurMoChip" title="Click to select month &amp; year"><div class="d-lbl">${activeMonthLbl.toUpperCase()} ▾</div><div class="d-amt">${inr(monthPaidNet)}</div><div class="d-sub">${monthBills.length} bills</div></button>
          ${last5.map((d) => {
            const dbills = allSorted.filter((b) => istDateIso(b.settledAtMs) === d.iso);
            const dNet = dbills.filter((x) => x.status === 'paid').reduce((a, x) => a + x.grandTotal, 0);
            return `<button class="day-chip ${ledScope === 'date' && ledDateSel === d.iso ? 'active' : ''}" data-ld-iso="${d.iso}"><div class="d-lbl">${d.label.toUpperCase()}</div><div class="d-amt">${inr(dNet)}</div><div class="d-sub">${dbills.length} bills · ${d.wd}</div></button>`;
          }).join('')}
        </div>
        <div class="kpi-row">
          <div class="kpi"><div class="k-lbl">Net Total</div><div class="k-val">${inr(run)}</div><div class="k-sub">${paidRows.length} paid</div></div>
          <div class="kpi"><div class="k-lbl">Cash</div><div class="k-val">${inr(cashTot)}</div></div>
          <div class="kpi"><div class="k-lbl">UPI</div><div class="k-val">${inr(upiTot)}</div></div>
        </div>
        <div class="toolbar-row" style="flex-wrap:wrap">
          <input id="ledSearchIn" type="search" placeholder="Search bill #, staff, device, mobile, table…" value="${esc(ledSearch)}" style="flex:1;min-width:220px" />
          ${['all', 'Cash', 'UPI', 'Card', 'Split'].map((m) => `<button class="chip ${ledMode === m ? 'active' : ''}" data-lm="${m}">${m === 'all' ? 'All Modes' : m}</button>`).join('')}
          <button class="chip active" id="ledSortBtn">${ledAsc ? 'Bill # ↑' : 'Bill # ↓'}</button>
        </div>
        ${staffOpts.length ? `<div class="chips-row wrap"><button class="chip chip-info ${ledStaff === 'all' ? 'active' : ''}" data-ls="all">All Staff</button>${staffOpts.map((s) => `<button class="chip chip-info ${ledStaff === s ? 'active' : ''}" data-ls="${esc(s)}">${esc(s)}</button>`).join('')}</div>` : ''}
      </div>
      <div class="data-table-wrap"><table class="data-table"><thead><tr><th>Bill #</th><th>Date / Time</th><th>Area &amp; Guest</th><th>Billed By (Device)</th><th>Mode</th><th class="num">GST</th><th class="num">Amount</th><th class="num">Running</th><th>Status</th><th></th></tr></thead><tbody>
        ${rows.length ? rows.map(({ b, run: rv }) => `<tr class="${b.status === 'cancelled' ? 'cancelled' : ''}">
          <td><strong class="gold">${esc(b.invoiceNo)}</strong></td>
          <td>${istDateShort(b.settledAtMs)}<div class="small muted">${istTimeShort(b.settledAtMs)}</div></td>
          <td><strong>${esc(b.spaceName)}</strong><div class="small muted">${esc(b.customerPhone || '—')}${b.customerName ? ` · ${esc(b.customerName)}` : ''}</div></td>
          <td><span class="by-pill">${esc(b.staffName || 'Staff')}${b.deviceName ? ` (${esc(b.deviceName)})` : ''}</span></td>
          <td>${esc(b.paymentMode)}${b.orderType === 'token' ? '<div class="small warn">TOKEN</div>' : ''}</td>
          <td class="num">${inr(b.cgstAmount + b.sgstAmount, true)}</td>
          <td class="num gold-hi"><strong>${inr(b.grandTotal, true)}</strong></td>
          <td class="num gold"><strong>${inr(rv, true)}</strong></td>
          <td><span class="badge badge-${esc(b.status)}">${esc(b.status)}</span></td>
          <td style="white-space:nowrap">
            <button class="btn btn-sm" data-lp="${esc(b.id)}">Bill</button>
            ${b.orderType === 'token' ? `<button class="btn btn-sm btn-warn" data-ltk="${esc(b.id)}">Token</button>` : ''}
            ${isAdmin ? `<button class="btn btn-sm btn-outline-gold" data-le="${esc(b.id)}">Edit</button>` : ''}
            ${isAdmin && b.status !== 'cancelled' ? `<button class="btn btn-sm btn-danger-outline" data-lc="${esc(b.id)}">Cancel</button>` : ''}
            ${isAdmin && b.status === 'cancelled' ? `<button class="btn btn-sm btn-ok" data-lr="${esc(b.id)}">Restore</button>` : ''}
          </td>
        </tr>`).join('') : `<tr><td colspan="10" class="center muted" style="padding:24px">No bills in this view yet.</td></tr>`}
      </tbody></table></div>
    </div>`;

    el.querySelector('#ledAllChip')?.addEventListener('click', () => { ledScope = 'all'; ledDateSel = ''; renderLedger(); });
    el.querySelector('#ledCurMoChip')?.addEventListener('click', () => openLedgerMonthPicker());
    el.querySelectorAll('[data-ld-iso]').forEach((b) => b.onclick = () => { ledScope = 'date'; ledDateSel = b.dataset.ldIso; renderLedger(); });
    el.querySelector('#ledDatePick')?.addEventListener('change', (e) => {
      const val = e.target.value || '';
      if (!val) { ledScope = 'all'; ledDateSel = ''; }
      else {
        ledScope = 'date';
        ledDateSel = val;
        if (val.length >= 7) { ledYearSel = Number(val.slice(0, 4)) || ledYearSel; ledMonthSel = val.slice(0, 7); }
      }
      renderLedger();
    });
    el.querySelectorAll('[data-lm]').forEach((b) => b.onclick = () => { ledMode = b.dataset.lm; renderLedger(); });
    el.querySelectorAll('[data-ls]').forEach((b) => b.onclick = () => { ledStaff = b.dataset.ls; renderLedger(); });
    el.querySelector('#ledSortBtn').onclick = () => { ledAsc = !ledAsc; renderLedger(); };
    el.querySelector('#ledSearchIn').oninput = (e) => { ledSearch = e.target.value; renderLedger(); const inp = el.querySelector('#ledSearchIn'); inp.focus(); inp.setSelectionRange(ledSearch.length, ledSearch.length); };
    el.querySelectorAll('[data-lp]').forEach((b) => b.onclick = () => previewJob('bill', b.dataset.lp));
    el.querySelectorAll('[data-ltk]').forEach((b) => b.onclick = () => previewJob('token', b.dataset.ltk));
    el.querySelectorAll('[data-le]').forEach((b) => b.onclick = () => openBillEditDialog(b.dataset.le));
    el.querySelectorAll('[data-lr]').forEach((b) => b.onclick = async () => {
      await api(`/api/pos/bills/${b.dataset.lr}/restore`, { method: 'POST' });
      await loadBootstrap(true); toast('Bill restored');
    });
    el.querySelectorAll('[data-lc]').forEach((b) => b.onclick = async () => {
      const reason = prompt('Cancellation reason:', 'Cancelled by Admin');
      if (reason === null) return;
      try {
        await api(`/api/pos/bills/${b.dataset.lc}/cancel`, { method: 'POST', body: JSON.stringify({ reason }) });
        await loadBootstrap(true); toast('Bill cancelled');
      } catch (e) { toast(e.message); }
    });
  }

  // ==================== ADMIN: EDIT LEDGER BILL DIALOG ====================
  function openBillEditDialog(billId) {
    const orig = state.bills.find((b) => b.id === billId);
    if (!orig) return;
    let items = JSON.parse(JSON.stringify(orig.items || []));
    let spaceName = orig.spaceName || '';
    let custName = orig.customerName || '';
    let custPhone = orig.customerPhone || '';
    let staffVal = orig.staffName || '';
    let payMode = orig.paymentMode || 'Cash';
    let cashP = String(orig.cashPaid || 0), upiP = String(orig.upiPaid || 0), cardP = String(orig.cardPaid || 0);
    let discVal = String(orig.discountValue || 0), discType = orig.discountType || 'flat';
    let gstOn = !!orig.gstApplied;

    const draw = () => {
      const t = calcTotals(items, discVal, discType, gstOn);
      const body = $('billEditBody');
      body.innerHTML = `
        <div class="dlg-head"><h3 class="serif gold">Admin: Edit Bill ${esc(orig.invoiceNo)}</h3><button type="button" class="xbtn" data-close="billEditDialog">✕</button></div>
        <div class="row-2">
          <label class="field">Area / Table<input id="beArea" value="${esc(spaceName)}"/></label>
          <label class="field">Staff Name<input id="beStaff" value="${esc(staffVal)}"/></label>
        </div>
        <div class="row-2">
          <label class="field">Customer Name<input id="beName" value="${esc(custName)}"/></label>
          <label class="field">Mobile<input id="bePhone" value="${esc(custPhone)}"/></label>
        </div>
        <div class="split-line">
          <span class="small gold" style="font-weight:700">LINE ITEMS</span>
          <button type="button" class="btn btn-sm btn-outline-gold" id="beAddItemBtn">+ Add Line</button>
        </div>
        <div class="stack" style="gap:6px;max-height:190px;overflow-y:auto">
          ${items.map((l, i) => `<div class="edit-line-row">
            <input data-bi-n="${i}" value="${esc(l.name)}" placeholder="Item name"/>
            <input data-bi-q="${i}" type="number" min="1" value="${l.quantity}" title="Qty"/>
            <input data-bi-p="${i}" type="number" min="0" step="0.5" value="${l.unitPrice}" title="Unit Price"/>
            <button type="button" class="btn btn-sm btn-danger-outline" data-bi-rm="${i}">✕</button>
          </div>`).join('')}
        </div>
        <div class="row-3">
          <label class="field">Discount<input id="beDisc" type="number" min="0" value="${esc(discVal)}"/></label>
          <label class="field">Disc Type<select id="beDiscType"><option value="flat" ${discType === 'flat' ? 'selected' : ''}>Flat ₹</option><option value="percent" ${discType === 'percent' ? 'selected' : ''}>Percent %</option></select></label>
          <label class="field">Payment Mode<select id="beMode">${['Cash', 'UPI', 'Card', 'Split'].map((m) => `<option value="${m}" ${payMode === m ? 'selected' : ''}>${m}</option>`).join('')}</select></label>
        </div>
        ${payMode === 'Split' ? `<div class="row-3"><label class="field">Cash<input id="beCash" type="number" value="${esc(cashP)}"/></label><label class="field">UPI<input id="beUpi" type="number" value="${esc(upiP)}"/></label><label class="field">Card<input id="beCard" type="number" value="${esc(cardP)}"/></label></div>` : ''}
        <div class="split-line">
          <label class="check-row"><input id="beGst" type="checkbox" ${gstOn ? 'checked' : ''}/> GST Applied</label>
          <strong class="serif gold-hi" style="font-size:21px">New Total: ${inr(t.grand, true)}</strong>
        </div>
        <div class="dlg-foot">
          <button type="button" class="btn" data-close="billEditDialog">Cancel</button>
          <button type="button" class="btn btn-gold" id="beSaveBtn">Save Ledger Changes</button>
        </div>
      `;
      body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      const syncInputs = () => {
        spaceName = body.querySelector('#beArea').value;
        staffVal = body.querySelector('#beStaff').value;
        custName = body.querySelector('#beName').value;
        custPhone = body.querySelector('#bePhone').value;
        discVal = body.querySelector('#beDisc').value;
        discType = body.querySelector('#beDiscType').value;
        payMode = body.querySelector('#beMode').value;
        gstOn = body.querySelector('#beGst').checked;
        if (body.querySelector('#beCash')) { cashP = body.querySelector('#beCash').value; upiP = body.querySelector('#beUpi').value; cardP = body.querySelector('#beCard').value; }
        body.querySelectorAll('[data-bi-n]').forEach((el) => { items[Number(el.dataset.biN)].name = el.value; });
        body.querySelectorAll('[data-bi-q]').forEach((el) => { items[Number(el.dataset.biQ)].quantity = Math.max(1, Number(el.value) || 1); });
        body.querySelectorAll('[data-bi-p]').forEach((el) => { items[Number(el.dataset.biP)].unitPrice = Math.max(0, Number(el.value) || 0); });
      };
      body.querySelector('#beAddItemBtn').onclick = () => { syncInputs(); items.push({ lineId: 'ed-' + Date.now(), menuItemId: 'custom', name: 'New Item', variantLabel: 'Regular', diet: 'veg', unitPrice: 50, quantity: 1, note: '', sentToKitchenQty: 1 }); draw(); };
      body.querySelectorAll('[data-bi-rm]').forEach((b) => b.onclick = () => { syncInputs(); if (items.length > 1) items.splice(Number(b.dataset.biRm), 1); draw(); });
      body.querySelector('#beMode').onchange = () => { syncInputs(); draw(); };
      body.querySelector('#beGst').onchange = () => { syncInputs(); draw(); };
      body.querySelector('#beDisc').onchange = () => { syncInputs(); draw(); };
      body.querySelector('#beDiscType').onchange = () => { syncInputs(); draw(); };
      body.querySelector('#beSaveBtn').onclick = async () => {
        syncInputs();
        try {
          await api(`/api/pos/bills/${orig.id}`, {
            method: 'PUT',
            body: JSON.stringify({
              spaceName, staffName: staffVal, customerName: custName, customerPhone: custPhone,
              paymentMode: payMode, cashPaid: Number(cashP) || 0, upiPaid: Number(upiP) || 0, cardPaid: Number(cardP) || 0,
              discountValue: Number(discVal) || 0, discountType: discType, gstApplied: gstOn, items
            })
          });
          $('billEditDialog').close();
          await loadBootstrap(true);
          toast(`Updated ${orig.invoiceNo}`);
        } catch (e) { toast(e.message); }
      };
    };
    draw();
    $('billEditDialog').showModal();
  }

  // ==================== ADMIN: ADD / MANAGE CUSTOM CATEGORIES ====================
  function openCategoryDialog(onCreated = null) {
    const draw = () => {
      const body = $('catAddBody');
      const customCats = state.categories.filter((c) => String(c.id || '').startsWith('cat-custom-'));
      body.innerHTML = `
        <div class="dlg-head"><h3 class="serif gold">Add / Manage Categories</h3><button type="button" class="xbtn" data-close="catAddDialog">✕</button></div>
        <div class="small muted">Add extra categories like <strong>Ice Cream</strong>, <strong>Sweets</strong>, <strong>Extras / Add-ons</strong>, <strong>Mocktails</strong>, etc. Then click <strong>↑ Push to Phones</strong> when done.</div>
        <form id="newCatForm" class="stack" style="gap:8px;margin-top:6px">
          <div class="row-2">
            <label class="field">Category Name *<input id="ncName" required minlength="2" maxlength="32" placeholder="e.g. Ice Cream, Sweets, Extra Items"/></label>
            <label class="field">Group / Type<select id="ncGroup">
              <option value="Other / Extra">Other / Extra</option>
              <option value="Generic">Generic Dish</option>
              <option value="Beverages & Drinks">Beverages &amp; Drinks</option>
              <option value="Desserts & Sweets">Desserts &amp; Sweets</option>
              <option value="Snacks & Fast Food">Snacks &amp; Fast Food</option>
            </select></label>
          </div>
          <button type="submit" class="btn btn-gold">+ Create Category</button>
        </form>
        <div class="small gold" style="font-weight:700;margin-top:8px">CUSTOM CATEGORIES (${customCats.length})</div>
        <div class="stack" style="max-height:200px;overflow-y:auto;gap:6px">
          ${customCats.length ? customCats.map((c) => {
            const cnt = state.menuItems.filter((m) => m.categoryId === c.id).length;
            return `<div class="info-strip" style="align-items:center">
              <div><strong>${esc(c.name)}</strong> <span class="small muted">· ${esc(c.group || 'Other / Extra')} · ${cnt} item(s)</span></div>
              <button type="button" class="btn btn-sm btn-danger-outline" data-cdel="${esc(c.id)}" ${cnt > 0 ? 'disabled title="Move/delete items first"' : ''}>Delete</button>
            </div>`;
          }).join('') : `<div class="small muted">No custom categories yet.</div>`}
        </div>
        <div class="dlg-foot"><button type="button" class="btn" data-close="catAddDialog">Close</button></div>
      `;
      body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      body.querySelector('#newCatForm').onsubmit = async (e) => {
        e.preventDefault();
        const cname = body.querySelector('#ncName').value.trim();
        const cgroup = body.querySelector('#ncGroup').value;
        try {
          const res = await api('/api/pos/categories', { method: 'POST', body: JSON.stringify({ name: cname, group: cgroup }) });
          await loadBootstrap(true);
          toast(`Category "${res.category?.name || cname}" created!`);
          if (typeof onCreated === 'function' && res.category?.id) {
            $('catAddDialog').close();
            onCreated(res.category.id);
            return;
          }
          draw();
        } catch (err) { toast(err.message); }
      };
      body.querySelectorAll('[data-cdel]').forEach((b) => b.onclick = async () => {
        if (!confirm('Delete this empty custom category?')) return;
        try {
          await api(`/api/pos/categories/${encodeURIComponent(b.dataset.cdel)}`, { method: 'DELETE' });
          await loadBootstrap(true);
          toast('Category deleted');
          draw();
        } catch (err) { toast(err.message); }
      });
    };
    draw();
    $('catAddDialog').showModal();
  }

  // ==================== ADMIN: MENU & PRICES EDITOR DIALOG ====================
  function openMenuEditDialog(itemId = null) {
    const existing = itemId ? state.menuItems.find((m) => m.id === itemId) : null;
    let name = existing ? existing.name : '';
    let catId = existing ? existing.categoryId : (state.categories[0]?.id || 'cat-beverages');
    let subCat = existing ? (existing.subCategory || '') : '';
    let diet = existing ? existing.diet : 'veg';
    let desc = existing ? (existing.description || '') : '';
    let available = existing ? !!existing.available : true;
    let variants = existing ? JSON.parse(JSON.stringify(existing.variants || [])) : [{ id: '', label: 'Regular', price: 50 }];

    const draw = () => {
      const body = $('menuEditBody');
      const allSubs = [...new Set(state.menuItems.map((m) => (m.subCategory || '').trim()).filter(Boolean))].sort();
      body.innerHTML = `
        <div class="dlg-head"><h3 class="serif gold">${existing ? `Edit Dish & Price` : 'Add New Menu Item'}</h3><button type="button" class="xbtn" data-close="menuEditDialog">✕</button></div>
        <div class="row-2">
          <label class="field">Dish / Item Name *<input id="meName" value="${esc(name)}" placeholder="e.g. Vanilla Ice Cream, Extra Raita"/></label>
          <div class="field">
            <div class="split-line" style="margin-bottom:2px"><span>Category</span><button type="button" class="btn btn-sm btn-outline-gold" id="meNewCatBtn" style="padding:1px 7px;font-size:10.5px">+ New Category</button></div>
            <select id="meCat">${state.categories.map((c) => `<option value="${esc(c.id)}" ${c.id === catId ? 'selected' : ''}>${esc(c.name)}${String(c.id).startsWith('cat-custom-') ? ` (${esc(c.group || 'Extra')})` : ''}</option>`).join('')}</select>
          </div>
        </div>
        <div class="row-2">
          <label class="field">Sub-Category (pick or type new)
            <input id="meSubCat" list="meSubCatList" value="${esc(subCat)}" placeholder="e.g. Curries, Mocktails, Extra, Add-on"/>
            <datalist id="meSubCatList">${allSubs.map((sc) => `<option value="${esc(sc)}"></option>`).join('')}</datalist>
          </label>
          <label class="field">Item Type / Diet<select id="meDiet">
            <option value="veg" ${diet === 'veg' ? 'selected' : ''}>Veg</option>
            <option value="egg" ${diet === 'egg' ? 'selected' : ''}>Egg</option>
            <option value="nonveg" ${diet === 'nonveg' ? 'selected' : ''}>Non-Veg</option>
            <option value="drink" ${diet === 'drink' ? 'selected' : ''}>Drink / Beverage</option>
            <option value="sweet" ${diet === 'sweet' ? 'selected' : ''}>Sweet / Dessert</option>
            <option value="other" ${diet === 'other' ? 'selected' : ''}>Other / Extra</option>
          </select></label>
        </div>
        <label class="field">Description<input id="meDesc" value="${esc(desc)}" placeholder="Optional short note"/></label>
        <label class="check-row"><input id="meAvail" type="checkbox" ${available ? 'checked' : ''}/> Available (In Stock)</label>
        <div class="split-line"><span class="small gold" style="font-weight:700">VARIANTS &amp; PRICES (₹)</span><button type="button" class="btn btn-sm btn-outline-gold" id="meAddVar">+ Add Price Variant</button></div>
        <div class="stack" style="gap:6px">${variants.map((v, i) => `<div class="edit-var-row">
          <input data-mv-l="${i}" value="${esc(v.label)}" placeholder="Label (e.g. Half, Full, 6pc)"/>
          <input data-mv-p="${i}" type="number" min="1" step="0.5" value="${v.price}" placeholder="Price ₹"/>
          <button type="button" class="btn btn-sm btn-danger-outline" data-mv-rm="${i}">✕</button>
        </div>`).join('')}</div>
        <div class="dlg-foot" style="justify-content:space-between">
          <div>${existing ? `<button type="button" class="btn btn-danger-outline" id="meDelBtn">Delete Dish</button>` : ''}</div>
          <div style="display:flex;gap:8px">
            <button type="button" class="btn" data-close="menuEditDialog">Cancel</button>
            <button type="button" class="btn btn-gold" id="meSaveBtn">${existing ? 'Save Changes' : 'Add Dish'}</button>
          </div>
        </div>
      `;
      body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      const sync = () => {
        name = body.querySelector('#meName').value;
        catId = body.querySelector('#meCat').value;
        subCat = body.querySelector('#meSubCat').value;
        diet = body.querySelector('#meDiet').value;
        desc = body.querySelector('#meDesc').value;
        available = body.querySelector('#meAvail').checked;
        body.querySelectorAll('[data-mv-l]').forEach((e) => { variants[Number(e.dataset.mvL)].label = e.value; });
        body.querySelectorAll('[data-mv-p]').forEach((e) => { variants[Number(e.dataset.mvP)].price = Number(e.value) || 0; });
      };
      body.querySelector('#meNewCatBtn').onclick = () => {
        sync();
        openCategoryDialog((newCatId) => { catId = newCatId; draw(); });
      };
      body.querySelector('#meAddVar').onclick = () => { sync(); variants.push({ id: '', label: 'Full', price: 100 }); draw(); };
      body.querySelectorAll('[data-mv-rm]').forEach((b) => b.onclick = () => { sync(); if (variants.length > 1) variants.splice(Number(b.dataset.mvRm), 1); draw(); });
      body.querySelector('#meDelBtn')?.addEventListener('click', async () => {
        if (!confirm(`Delete "${existing.name}" from the menu?`)) return;
        await api(`/api/pos/menu/${existing.id}`, { method: 'DELETE' });
        $('menuEditDialog').close();
        await loadBootstrap(true); toast('Dish deleted');
      });
      body.querySelector('#meSaveBtn').onclick = async () => {
        sync();
        const cleanVars = variants.filter((v) => v.label.trim() && v.price > 0);
        if (!name.trim() || !cleanVars.length) { toast('Enter dish name and valid price'); return; }
        try {
          if (existing) {
            await api(`/api/pos/menu/${existing.id}`, { method: 'PUT', body: JSON.stringify({ name, categoryId: catId, subCategory: subCat.trim(), diet, description: desc, available, variants: cleanVars }) });
            toast(`Updated ${name}`);
          } else {
            await api('/api/pos/menu/add', { method: 'POST', body: JSON.stringify({ name, categoryId: catId, subCategory: subCat.trim(), diet, price: cleanVars[0].price, label: cleanVars[0].label, variants: cleanVars }) });
            toast(`Added ${name}`);
          }
          $('menuEditDialog').close();
          await loadBootstrap(true);
        } catch (e) { toast(e.message); }
      };
    };
    draw();
    $('menuEditDialog').showModal();
  }

  // ==================== ADMIN: TABLE / CABIN EDITOR DIALOG ====================
  function openSpaceEditDialog(spaceId = null) {
    const sp = spaceId ? state.spaces.find((s) => s.id === spaceId) : null;
    const body = $('spaceEditBody');
    body.innerHTML = `
      <div class="dlg-head"><h3 class="serif gold">${sp ? `Edit ${esc(sp.name)}` : 'Add Table / Seating'}</h3><button type="button" class="xbtn" data-close="spaceEditDialog">✕</button></div>
      <div class="row-2">
        <label class="field">Code<input id="seCode" value="${esc(sp?.code || '')}" placeholder="e.g. T5, O6, C3"/></label>
        <label class="field">Type<select id="seType" ${sp?.id === 'PARCEL' ? 'disabled' : ''}>
          <option value="table" ${sp?.type === 'table' || !sp ? 'selected' : ''}>Indoor Table</option>
          <option value="outdoor" ${sp?.type === 'outdoor' ? 'selected' : ''}>Outdoor Table</option>
          <option value="cabin" ${sp?.type === 'cabin' ? 'selected' : ''}>Private Cabin</option>
          ${sp?.id === 'PARCEL' ? '<option value="parcel" selected>Parcel</option>' : ''}
        </select></label>
      </div>
      <label class="field">Display Name *<input id="seName" value="${esc(sp?.name || '')}" placeholder="e.g. Table 5, VIP Corner"/></label>
      <div class="row-2">
        <label class="field">Capacity (Seats)<input id="seCap" type="number" min="0" max="40" value="${sp?.capacity ?? 4}"/></label>
        <label class="field">Cabin Rate (₹/hr)<input id="seRate" type="number" min="0" value="${sp?.cabinCharge ?? state.settings.cabinHourlyRate}"/></label>
      </div>
      <label class="field">Description<input id="seDesc" value="${esc(sp?.description || '')}"/></label>
      <div class="dlg-foot" style="justify-content:space-between">
        <div>${sp && sp.id !== 'PARCEL' ? `<button type="button" class="btn btn-danger-outline" id="seDelBtn">Delete</button>` : ''}</div>
        <div style="display:flex;gap:8px">
          <button type="button" class="btn" data-close="spaceEditDialog">Cancel</button>
          <button type="button" class="btn btn-gold" id="seSaveBtn">${sp ? 'Save Table' : 'Add Table'}</button>
        </div>
      </div>
    `;
    body.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    body.querySelector('#seDelBtn')?.addEventListener('click', async () => {
      if (!confirm(`Delete ${sp.name}?`)) return;
      try {
        await api(`/api/pos/spaces/${sp.id}`, { method: 'DELETE' });
        $('spaceEditDialog').close();
        await loadBootstrap(true); toast('Table removed');
      } catch (e) { toast(e.message); }
    });
    body.querySelector('#seSaveBtn').onclick = async () => {
      const payload = {
        code: body.querySelector('#seCode').value.trim(),
        name: body.querySelector('#seName').value.trim(),
        type: body.querySelector('#seType').value,
        capacity: Number(body.querySelector('#seCap').value) || 4,
        cabinCharge: Number(body.querySelector('#seRate').value) || 0,
        description: body.querySelector('#seDesc').value.trim()
      };
      if (!payload.name) { toast('Enter table name'); return; }
      try {
        if (sp) await api(`/api/pos/spaces/${sp.id}`, { method: 'PUT', body: JSON.stringify(payload) });
        else await api('/api/pos/spaces', { method: 'POST', body: JSON.stringify(payload) });
        $('spaceEditDialog').close();
        await loadBootstrap(true); toast(sp ? 'Table updated' : 'Table added');
      } catch (e) { toast(e.message); }
    };
    $('spaceEditDialog').showModal();
  }

  // ==================== MASTER SYNC HUB & SETTINGS ====================
  function renderSyncAndSettings() {
    const s = state.settings;
    const hw = server.hardware || { installedPrinters: [], comPorts: [] };
    const devices = server.connectedDevices || [];
    const urls = server.urls || [];
    const tunnel = server.tunnel || { available: false, running: false, publicUrl: '', status: 'Stopped', lastError: '' };
    const tunnelBadgeCls = tunnel.publicUrl ? 'badge-free' : tunnel.running ? 'badge-warn' : 'badge-danger';
    const el = $('tab-sync');
    const menuFiltered = state.menuItems.filter((m) => !settingsMenuSearch || m.name.toLowerCase().includes(settingsMenuSearch.toLowerCase())).slice(0, 40);

    el.innerHTML = `<div class="two-col">
      <div class="stack">
        <!-- Master Hotel Wi-Fi Sync Hub -->
        <div class="card card-hi stack" style="border-color:var(--info)">
          <div class="split-line">
            <div>
              <div class="serif info" style="font-size:21px">Hotel Wi-Fi Sync Server (Port ${server.port})</div>
              <div class="small muted">Active Wi-Fi: <strong>${esc(server.wifiSsid || s.preferredWifiSsid || 'Not detected')}</strong>${server.wifiSignal ? ` · Signal ${esc(server.wifiSignal)}` : ''}${server.wifiRadio ? ` · ${esc(server.wifiRadio)}` : ''}${server.gatewayIp ? ` · Router ${esc(server.gatewayIp)}` : ''}</div>
            </div>
            <button class="btn btn-info btn-sm" id="syncRefreshBtn">Refresh</button>
          </div>
          <div class="url-box">
            <div>
              <div class="small muted">Same Wi-Fi URL (enter in Android POS → Settings → Host / Remote Sync URL):</div>
              <div class="url-mono">${esc(server.primaryUrl)}</div>
            </div>
            <button class="btn btn-info btn-sm" id="copyUrlBtn">Copy Wi-Fi URL</button>
          </div>
          <div style="display:flex;gap:14px;align-items:center;flex-wrap:wrap">
            <div style="background:#fff;padding:8px;border-radius:8px">${window.BMQR.toSvg(server.primaryUrl, 108)}</div>
            <div class="small stack" style="flex:1;gap:4px">
              <div><strong>All Detected Network IPs:</strong></div>
              ${urls.map((u) => `<div><code>${esc(u.url)}</code> <span class="muted">(${esc(u.name)}${u.isPrimary ? ' · Primary Wi-Fi' : ''})</span></div>`).join('') || '<div class="warn">Not connected to Wi-Fi yet</div>'}
              <div class="muted" style="margin-top:4px">On Android phones: Wi-Fi URL is <code>${esc(server.primaryUrl)}</code>. For 4G/5G mobile data, paste the Cloudflare link in Android Settings. Phones auto-sync every <strong>${Number(s.syncIntervalSeconds) || 15}s</strong> (controlled below).</div>
            </div>
          </div>

          <div class="section-label" style="margin:6px 0 2px">
            <span>Connected Phones (${devices.length})</span>
            <span style="display:flex;gap:8px;align-items:center">
              <span class="small muted">${server.totalSyncRequests} total syncs</span>
              <button class="btn btn-sm" id="scanWifiBtn" ${wifiScanLoading ? 'disabled' : ''}>${wifiScanLoading ? 'Scanning…' : 'Scan Wi-Fi Devices'}</button>
            </span>
          </div>
          <div class="data-table-wrap"><table class="data-table"><thead><tr><th>Device</th><th>Staff</th><th>IP</th><th>Last Sync</th><th class="num">Hits</th></tr></thead><tbody>
            ${devices.length ? devices.map((d) => `<tr>
              <td><strong>${esc(d.deviceName)}</strong></td>
              <td>${esc((d.staffNames || []).join(', ') || '—')}</td>
              <td><code>${esc(d.remoteIp)}</code></td>
              <td>${istTimeShort(d.lastSyncMs)}</td>
              <td class="num">${d.syncCount}</td>
            </tr>`).join('') : `<tr><td colspan="5" class="center muted" style="padding:16px">No phone has synced yet today. Once connected to ${esc(server.wifiSsid || 'Wi-Fi')} or mobile data, phones appear here live.</td></tr>`}
          </tbody></table></div>
          ${(state.loggedDevices || []).length ? `
          <div class="section-label" style="margin:6px 0 2px"><span>Logged-In Devices Registry (${state.loggedDevices.length})</span></div>
          <div class="data-table-wrap"><table class="data-table"><thead><tr><th>Device</th><th>Staff</th><th>Platform</th><th>Last Seen</th></tr></thead><tbody>
            ${state.loggedDevices.map((ld) => `<tr>
              <td><strong>${esc(ld.deviceName)}</strong></td>
              <td>${esc(ld.staffName)}</td>
              <td><span class="badge ${ld.platform === 'PC Master' ? 'badge-info' : 'badge-free'}">${esc(ld.platform)}${ld.appVersion ? ` v${esc(ld.appVersion)}` : ''}</span></td>
              <td>${istDateShort(ld.lastSeenMs)} ${istTimeShort(ld.lastSeenMs)}</td>
            </tr>`).join('')}
          </tbody></table></div>` : ''}
          ${scannedWifiDevices !== null ? `
          <div class="info-strip stack" style="gap:4px">
            <div class="small"><strong>Detected LAN/Wi-Fi Devices on ${esc(server.wifiSsid || 'Network')} (${scannedWifiDevices.length}):</strong></div>
            ${scannedWifiDevices.length ? `<div class="small muted" style="display:flex;flex-wrap:wrap;gap:6px">${scannedWifiDevices.map((d) => `<span><code>${esc(d.ip)}</code> (${esc(d.mac)})</span>`).join(' · ')}</div>` : `<div class="small muted">No neighbor devices found in ARP cache yet.</div>`}
          </div>` : ''}
          <div class="small muted">Firewall tip: if a phone on <code>${esc(server.wifiSsid || 'YourWiFi')}</code> cannot reach port 8080, right-click <code>Allow-WiFi-Port-8080.bat</code> and choose <strong>Run as administrator</strong> once.</div>
        </div>

        <!-- Mobile Data (4G/5G) Remote Sync Tunnel -->
        <div class="card card-hi stack" style="border-color:${tunnel.publicUrl ? 'var(--ok)' : 'var(--gold)'}">
          <div class="split-line">
            <div>
              <div class="serif ${tunnel.publicUrl ? 'ok' : 'gold'}" style="font-size:20px">Mobile Data Remote Sync (4G / 5G)</div>
              <div class="small muted">Lets phones outside hotel Wi-Fi (behind Jio AirFiber CGNAT) sync over encrypted HTTPS.</div>
            </div>
            <span class="badge ${tunnelBadgeCls}">${esc(tunnel.status || 'Stopped')}</span>
          </div>
          ${tunnel.publicUrl ? `
            <div class="url-box" style="border-color:var(--ok)">
              <div>
                <div class="small muted">Enter this HTTPS URL on phones using Mobile Data (4G/5G):</div>
                <div class="url-mono" style="color:var(--ok)">${esc(tunnel.publicUrl)}</div>
              </div>
              <button class="btn btn-ok btn-sm" id="copyTunnelBtn">Copy 4G URL</button>
            </div>
            <div style="display:flex;gap:14px;align-items:center;flex-wrap:wrap">
              <div style="background:#fff;padding:8px;border-radius:8px">${window.BMQR.toSvg(tunnel.publicUrl, 108)}</div>
              <div class="small stack" style="flex:1;gap:4px">
                <div><strong>Security Active:</strong> Only <code>/ping</code> &amp; <code>/sync</code> are reachable over this tunnel. Desktop POS UI, Ledger &amp; Admin endpoints stay strictly local on this PC.</div>
                <div class="muted">Note: Quick Tunnel URL changes each time this app or PC restarts. Phones on hotel Wi-Fi should keep using <code>${esc(server.primaryUrl)}</code>.</div>
              </div>
            </div>
          ` : `
            <div class="small muted">
              ${!tunnel.available
                ? '<code>cloudflared.exe</code> was not found next to <code>UniversalPos-Master.exe</code>. Place it in the app folder to enable 4G/5G mobile data sync.'
                : tunnel.running
                  ? 'Connecting to Cloudflare edge… live HTTPS URL will appear here automatically in a few seconds.'
                  : 'Tunnel is currently stopped. Click <strong>Start Mobile Tunnel</strong> to generate a live HTTPS sync link for phones on 4G/5G.'}
            </div>
          `}
          ${tunnel.lastError ? `<div class="small danger">${esc(tunnel.lastError)}</div>` : ''}
          <div class="row-2">
            <button class="btn btn-ok" id="tunnelStartBtn" ${!tunnel.available || tunnel.running ? 'disabled' : ''}>Start Mobile Tunnel</button>
            <button class="btn btn-danger-outline" id="tunnelStopBtn" ${!tunnel.running ? 'disabled' : ''}>Stop Tunnel</button>
          </div>
        </div>

        <!-- Admin Menu & Price Manager OR Locked Card -->
        ${isAdmin ? `
        <div class="card stack">
          <div class="split-line">
            <div>
              <div class="serif gold" style="font-size:20px">Menu &amp; Prices (${state.menuItems.length} items)</div>
              <div class="small muted">${state.catalogUpdatedAt ? `Phones pushed: ${istDateShort(state.catalogUpdatedAt)} ${istTimeShort(state.catalogUpdatedAt)}` : 'Edit freely — push when ready'}${state.webMenuUpdatedAt ? ` · QR Web updated: ${istDateShort(state.webMenuUpdatedAt)} ${istTimeShort(state.webMenuUpdatedAt)}` : ''}</div>
            </div>
            <div style="display:flex;gap:6px;flex-wrap:wrap">
              <button class="btn btn-ok btn-sm" id="pushCatalogBtn" title="Push menu, prices &amp; tables to phones on next sync AND update QR webpage">↑ Push to Phones</button>
              <button class="btn btn-info btn-sm" id="pushWebMenuBtn" title="Refresh menu on all open customer QR ordering webpages">↑ Update QR Webpage</button>
              <button class="btn btn-outline-gold btn-sm" id="addCatBtn">+ Category</button>
              <button class="btn btn-gold btn-sm" id="addDishBtn">+ Add Item</button>
            </div>
          </div>
          <input id="setMenuSearch" type="search" placeholder="Search dish to edit price, name, or stock…" value="${esc(settingsMenuSearch)}" />
          <div class="stack" style="max-height:320px;overflow-y:auto;gap:6px">${menuFiltered.map((m) => `
            <div class="info-strip" style="align-items:center">
              <div style="display:flex;align-items:center;gap:8px;flex:1;min-width:0"><span class="diet-dot ${esc(m.diet)}"></span><div style="min-width:0"><strong>${esc(m.name)}</strong><div class="small muted">${m.variants.map((v) => `${esc(v.label)} ${inr(v.price)}`).join(' · ')}</div></div></div>
              <div style="display:flex;gap:6px;align-items:center">
                <button class="btn btn-sm btn-outline-gold" data-medit="${esc(m.id)}">Edit Price</button>
                <button class="badge ${m.available ? 'badge-free' : 'badge-danger'}" style="cursor:pointer" data-mtog="${esc(m.id)}" data-avail="${!m.available}">${m.available ? 'IN STOCK' : 'SOLD OUT'}</button>
              </div>
            </div>`).join('')}</div>
        </div>` : `
        <div class="lock-banner">
          <div style="font-size:28px">🔒</div>
          <div class="serif gold" style="font-size:20px">Admin Controls Locked</div>
          <div class="small muted" style="max-width:420px">You are signed in as <strong>User (${esc(staffName)})</strong>. You can bill, print KOT/receipts, book cabins, add expenses &amp; view ledger. Sign in as Admin with password to change menu, prices, tables, UPI ID, settings, or edit the ledger.</div>
          <button class="btn btn-gold" id="unlockAdminBtn">Unlock Master Admin Login</button>
        </div>`}
      </div>

      <!-- Admin Only: Table Manager + Printer + Restaurant / UPI / Password -->
      <div class="stack">
        ${isAdmin ? `
        <div class="card stack">
          <div class="split-line">
            <div class="serif gold" style="font-size:20px">Tables &amp; Cabins (${state.spaces.length})</div>
            <div style="display:flex;gap:6px;flex-wrap:wrap">
              <button class="btn btn-ok btn-sm" id="pushTablesBtn" title="Push table &amp; cabin updates to phones on next sync">↑ Push to Phones</button>
              <button class="btn btn-gold btn-sm" id="addSpaceBtn">+ Add Table</button>
            </div>
          </div>
          <div class="stack" style="max-height:220px;overflow-y:auto;gap:6px">${state.spaces.map((sp) => `
            <div class="info-strip" style="align-items:center">
              <div><strong>${esc(sp.name)}</strong> <span class="small muted">(${esc(sp.code)} · ${esc(sp.type)} · ${sp.capacity} seats${sp.type === 'cabin' ? ` · ₹${sp.cabinCharge}/hr` : ''})</span></div>
              <button class="btn btn-sm btn-outline-gold" data-sedit="${esc(sp.id)}">Edit</button>
            </div>`).join('')}</div>
        </div>

        <div class="card card-hi stack">
          <div class="serif gold" style="font-size:20px">Universal Thermal Printer (USB / Bluetooth / Network)</div>
          <div class="row-2">
            <label class="field">Mode<select id="pMode">
              <option value="usb-raw" ${s.printer.mode === 'usb-raw' ? 'selected' : ''}>USB RAW (Windows Spooler)</option>
              <option value="serial-com" ${s.printer.mode === 'serial-com' ? 'selected' : ''}>Bluetooth / Serial (COM Port)</option>
              <option value="tcp-9100" ${s.printer.mode === 'tcp-9100' ? 'selected' : ''}>LAN / Wi-Fi Thermal (TCP 9100)</option>
              <option value="browser" ${s.printer.mode === 'browser' ? 'selected' : ''}>Preview Only</option>
            </select></label>
            <label class="field">Paper Width<select id="pWidth">
              <option value="32" ${s.printer.lineWidth === 32 ? 'selected' : ''}>58mm (32 cols)</option>
              <option value="40" ${s.printer.lineWidth === 40 ? 'selected' : ''}>76mm (40 cols)</option>
              <option value="48" ${s.printer.lineWidth === 48 ? 'selected' : ''}>80mm (48 cols)</option>
            </select></label>
          </div>
          <div class="row-2">
            <label class="field">Windows USB Printer<select id="pName">${(hw.installedPrinters.length ? hw.installedPrinters : [s.printer.printerName || '']).map((p) => `<option value="${esc(p)}" ${p === s.printer.printerName ? 'selected' : ''}>${esc(p || '(None detected)')}</option>`).join('')}</select></label>
            <label class="field">Bluetooth / COM Port<select id="pCom">${(hw.comPorts.length ? hw.comPorts : [s.printer.comPort || 'COM1']).map((c) => `<option value="${esc(c)}" ${c === s.printer.comPort ? 'selected' : ''}>${esc(c)}</option>`).join('')}</select></label>
          </div>
          <div class="row-2">
            <label class="field">Network Printer IP (TCP 9100)<input id="pNetHost" value="${esc(s.printer.networkHost || '')}" placeholder="e.g. 192.168.1.50"/></label>
            <label class="field">TCP Port<input id="pNetPort" type="number" min="1" max="65535" value="${Number(s.printer.networkPort) || 9100}"/></label>
          </div>
          <label class="check-row"><input id="pDrawer" type="checkbox" ${s.printer.openCashDrawer ? 'checked' : ''}/> Kick RJ11 Cash Drawer on paid bill</label>
          <div class="small muted">Works with any 58/76/80mm ESC/POS thermal printer: USB (winspool), paired Bluetooth COM port, or LAN/Wi-Fi IP on port 9100.</div>
          <div class="row-2">
            <button class="btn" id="pTestPreview">Preview Test</button>
            <button class="btn btn-ok" id="pTestPrintUsb">Test USB</button>
            <button class="btn btn-info" id="pTestPrintBt">Test BT / COM</button>
            <button class="btn btn-outline-gold" id="pTestPrintNet">Test LAN 9100</button>
          </div>
        </div>

        <div class="card stack" style="border-color:${s.ecosystem?.mode === 'online' ? 'var(--ok)' : 'var(--gold-border)'}">
          <div class="row-2" style="align-items:center">
            <div class="serif gold" style="font-size:20px">Ecosystem Mode, Cloud Domain, Payments &amp; OTP</div>
            <span class="badge ${s.ecosystem?.mode === 'online' ? 'badge-ok' : 'badge-warn'}">${s.ecosystem?.mode === 'online' ? 'ONLINE MODE' : 'OFFLINE LAN MODE'}</span>
          </div>
          <div class="small muted">Offline mode keeps everything on local Wi-Fi only (no API keys needed). Switching to <strong>Online</strong> validates HTTPS domain, Sync API Key, and any enabled payment/OTP keys.</div>
          <div class="row-2">
            <label class="field">Ecosystem Mode<select id="ecoMode">
              <option value="offline" ${(s.ecosystem?.mode || 'offline') === 'offline' ? 'selected' : ''}>Offline (Local Wi-Fi Only)</option>
              <option value="online" ${s.ecosystem?.mode === 'online' ? 'selected' : ''}>Online (Cloudflare / Domain + Keys)</option>
            </select></label>
            <label class="field">Public Domain / Cloudflare HTTPS URL<input id="ecoDomain" value="${esc(s.ecosystem?.publicDomain || '')}" placeholder="https://order.example.com"/></label>
          </div>
          <label class="field">Allowed Custom Domains (comma-separated)<input id="ecoAllowed" value="${esc(s.ecosystem?.allowedDomains || '')}" placeholder="order.example.com, pos.example.com"/></label>
          <div class="row-2" style="align-items:end">
            <label class="field">Sync API Key ${s.ecosystem?.hasSyncApiKey ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="ecoSyncKey" type="password" placeholder="${s.ecosystem?.hasSyncApiKey ? 'Leave blank to keep saved key' : 'Min 16 chars (generate →)'}"/></label>
            <button type="button" class="btn btn-info" id="genSyncKeyBtn">Generate Key</button>
          </div>
          <div class="row-2">
            <label class="check-row"><input id="ecoAllowQr" type="checkbox" ${s.ecosystem?.allowPublicQrOrders ? 'checked' : ''}/> Allow Public QR Orders via Cloudflare/Domain</label>
            <label class="check-row"><input id="ecoReqKey" type="checkbox" ${s.ecosystem?.requireSyncApiKeyOnline !== false ? 'checked' : ''}/> Require Sync API Key in Online mode</label>
          </div>

          <div class="divider" style="border-top:1px solid var(--gold-border);margin:4px 0"></div>
          <div class="serif ok" style="font-size:16px">Online Payment Gateway (Razorpay / Other)</div>
          <div class="row-2">
            <label class="check-row"><input id="pgEnabled" type="checkbox" ${s.paymentGateway?.enabled ? 'checked' : ''}/> Enable Online Payment</label>
            <label class="check-row"><input id="pgPrepay" type="checkbox" ${s.paymentGateway?.requirePrepayForQr ? 'checked' : ''}/> Require Pre-Pay on QR Orders</label>
          </div>
          <div class="row-2">
            <label class="field">Provider<select id="pgProvider">
              <option value="none" ${(s.paymentGateway?.provider || 'none') === 'none' ? 'selected' : ''}>None</option>
              <option value="razorpay" ${s.paymentGateway?.provider === 'razorpay' ? 'selected' : ''}>Razorpay</option>
              <option value="cashfree" ${s.paymentGateway?.provider === 'cashfree' ? 'selected' : ''}>Cashfree</option>
              <option value="phonepe" ${s.paymentGateway?.provider === 'phonepe' ? 'selected' : ''}>PhonePe</option>
              <option value="stripe" ${s.paymentGateway?.provider === 'stripe' ? 'selected' : ''}>Stripe</option>
              <option value="upi" ${s.paymentGateway?.provider === 'upi' ? 'selected' : ''}>Direct UPI Link</option>
            </select></label>
            <label class="field">Currency<input id="pgCurrency" value="${esc(s.paymentGateway?.currency || 'INR')}" maxlength="6"/></label>
          </div>
          <label class="field">Key ID / App ID<input id="pgKeyId" value="${esc(s.paymentGateway?.keyId || '')}" placeholder="rzp_live_... or rzp_test_..."/></label>
          <div class="row-2">
            <label class="field">Key Secret ${s.paymentGateway?.hasKeySecret ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="pgKeySecret" type="password" placeholder="${s.paymentGateway?.hasKeySecret ? 'Leave blank to keep saved' : 'Enter Key Secret'}"/></label>
            <label class="field">Webhook Secret ${s.paymentGateway?.hasWebhookSecret ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="pgWebhookSecret" type="password" placeholder="${s.paymentGateway?.hasWebhookSecret ? 'Leave blank to keep saved' : 'Optional webhook secret'}"/></label>
          </div>

          <div class="divider" style="border-top:1px solid var(--gold-border);margin:4px 0"></div>
          <div class="serif info" style="font-size:16px">OTP &amp; 2FA Verification (Master, Staff &amp; Domains)</div>
          <div class="info-strip" style="align-items:center">
            <span class="small muted">${s.otp?.firstMasterLoginCompleted ? 'First Master Login completed — OTP is active for every login when Mobile, Email or TOTP is set below.' : 'First Master Login completed? No — OTP activates automatically after first login.'}</span>
            <span class="badge ${s.otp?.firstMasterLoginCompleted && (s.otp?.adminOtpMobile || s.otp?.adminOtpEmail || s.otp?.hasTotpSecret) ? 'badge-ok' : 'badge-warn'}">${s.otp?.firstMasterLoginCompleted && (s.otp?.adminOtpMobile || s.otp?.adminOtpEmail || s.otp?.hasTotpSecret) ? 'MASTER OTP ON' : 'SETUP'}</span>
          </div>
          <div class="row-2">
            <label class="field">Master OTP Mobile Number<input id="otpAdminMobile" value="${esc(s.otp?.adminOtpMobile || '')}" placeholder="+91 98XXXXXXXX"/></label>
            <label class="field">Master OTP Email Address<input id="otpAdminEmail" type="email" value="${esc(s.otp?.adminOtpEmail || '')}" placeholder="owner@example.com"/></label>
          </div>
          <label class="field">Preferred Master OTP Channel<select id="otpAdminChannel">
            <option value="auto" ${(s.otp?.adminOtpChannel || 'auto') === 'auto' ? 'selected' : ''}>Auto (Mobile / Email / TOTP)</option>
            <option value="mobile" ${s.otp?.adminOtpChannel === 'mobile' ? 'selected' : ''}>Mobile SMS</option>
            <option value="email" ${s.otp?.adminOtpChannel === 'email' ? 'selected' : ''}>Email (SMTP)</option>
            <option value="totp" ${s.otp?.adminOtpChannel === 'totp' ? 'selected' : ''}>Authenticator App (TOTP)</option>
          </select></label>
          <label class="check-row"><input id="otpEnabled" type="checkbox" ${s.otp?.enabled ? 'checked' : ''}/> Enable OTP / 2FA Layer (Staff / QR / Domains)</label>
          <div class="row-2">
            <label class="check-row"><input id="otpAdmin" type="checkbox" ${s.otp?.requireOtpOnAdminLogin ? 'checked' : ''}/> Master / Admin Login</label>
            <label class="check-row"><input id="otpStaff" type="checkbox" ${s.otp?.requireOtpOnStaffLogin ? 'checked' : ''}/> Staff Login (PC &amp; Phone)</label>
            <label class="check-row"><input id="otpQr" type="checkbox" ${s.otp?.requireOtpOnQrOrder ? 'checked' : ''}/> QR Orders</label>
            <label class="check-row"><input id="otpDomain" type="checkbox" ${s.otp?.requireOtpOnDomainAccess ? 'checked' : ''}/> Domain Access</label>
          </div>
          <div class="row-2">
            <label class="field">SMS / OTP Provider<select id="otpProvider">
              <option value="none" ${(s.otp?.provider || 'none') === 'none' ? 'selected' : ''}>None</option>
              <option value="totp" ${s.otp?.provider === 'totp' ? 'selected' : ''}>TOTP Authenticator (Offline)</option>
              <option value="smtp" ${s.otp?.provider === 'smtp' ? 'selected' : ''}>Email SMTP Only</option>
              <option value="msg91" ${s.otp?.provider === 'msg91' ? 'selected' : ''}>MSG91 SMS</option>
              <option value="twilio" ${s.otp?.provider === 'twilio' ? 'selected' : ''}>Twilio SMS (SID:TOKEN)</option>
              <option value="fast2sms" ${s.otp?.provider === 'fast2sms' ? 'selected' : ''}>Fast2SMS</option>
              <option value="webhook" ${s.otp?.provider === 'webhook' ? 'selected' : ''}>Custom HTTPS Webhook</option>
            </select></label>
            <label class="field">Sender / Template ID / From<input id="otpSender" value="${esc(s.otp?.senderId || '')}" placeholder="Template ID or +1..."/></label>
          </div>
          <div class="row-2">
            <label class="field">SMS API Key ${s.otp?.hasApiKey ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="otpApiKey" type="password" placeholder="${s.otp?.hasApiKey ? 'Leave blank to keep saved' : 'Provider API Key'}"/></label>
            <label class="field">Webhook URL (HTTPS)<input id="otpWebhook" value="${esc(s.otp?.webhookUrl || '')}" placeholder="https://hooks.example.com/otp"/></label>
          </div>
          <div class="small muted" style="font-weight:700;margin-top:2px">Email OTP Delivery (SMTP — Gmail / Outlook / Zoho / Brevo)</div>
          <div class="row-2">
            <label class="field">SMTP Host<input id="otpSmtpHost" value="${esc(s.otp?.smtpHost || '')}" placeholder="smtp.gmail.com"/></label>
            <label class="field">SMTP Port<input id="otpSmtpPort" type="number" min="1" max="65535" value="${Number(s.otp?.smtpPort) || 587}"/></label>
          </div>
          <div class="row-2">
            <label class="field">SMTP User<input id="otpSmtpUser" value="${esc(s.otp?.smtpUser || '')}" placeholder="you@gmail.com"/></label>
            <label class="field">SMTP Password / App Pass ${s.otp?.hasSmtpPassword ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="otpSmtpPass" type="password" placeholder="${s.otp?.hasSmtpPassword ? 'Leave blank to keep saved' : 'App Password'}"/></label>
          </div>
          <div class="row-2" style="align-items:center">
            <label class="field">From Email<input id="otpSmtpFrom" type="email" value="${esc(s.otp?.smtpFromEmail || '')}" placeholder="no-reply@example.com"/></label>
            <label class="check-row" style="margin-top:14px"><input id="otpSmtpSsl" type="checkbox" ${s.otp?.smtpUseSsl !== false ? 'checked' : ''}/> Use SSL/TLS</label>
          </div>
          <div class="info-strip" style="align-items:center;flex-wrap:wrap;gap:8px">
            <span class="small muted">${s.otp?.hasTotpSecret ? 'TOTP Secret configured ✓' : 'No TOTP secret generated yet'} · Recovery codes left: <strong>${Number(s.otp?.recoveryCodesRemaining || 0)}</strong></span>
            <div style="display:flex;gap:6px;flex-wrap:wrap">
              <button type="button" class="btn btn-sm btn-outline-gold" id="genTotpBtn">Generate TOTP Secret</button>
              <button type="button" class="btn btn-sm btn-info" id="genRecCodesBtn">Generate Recovery Codes</button>
            </div>
          </div>
          <div id="totpRevealBox" class="card hidden" style="padding:8px;font-family:monospace;font-size:11.5px;word-break:break-all;background:#0d1812;border-color:var(--ok)"></div>
          <div id="ecoErrBox" class="small danger hidden"></div>
        </div>

        <div class="card stack">
          <div class="serif gold" style="font-size:20px">Enterprise Tools (KDS, Audit, Inventory, Backup, Multi-Branch)</div>
          <div class="row-2">
            <a class="btn btn-info" style="text-align:center;text-decoration:none" href="/kitchen" target="_blank">Open Kitchen Display (/kitchen)</a>
            <label class="field">Menu / KDS Language<select id="sLang">
              <option value="en" ${(s.language || 'en') === 'en' ? 'selected' : ''}>English</option>
              <option value="hi" ${s.language === 'hi' ? 'selected' : ''}>Hindi / Regional</option>
              <option value="bilingual" ${s.language === 'bilingual' ? 'selected' : ''}>Bilingual (EN + Local)</option>
            </select></label>
          </div>
          <div class="row-2">
            <label class="field">Daily P&amp;L Email Recipient<input id="sDailyEmail" type="email" value="${esc(s.dailyEmailRecipient || '')}" placeholder="owner@example.com"/></label>
            <label class="field">Backup Encryption Passphrase ${s.hasBackupPassphrase ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="sBackupPass" type="password" placeholder="${s.hasBackupPassphrase ? 'Leave blank to keep saved' : 'Min 6 chars for AES-256'}"/></label>
          </div>
          <div class="row-3">
            <button type="button" class="btn btn-ok btn-sm" id="emailDailyBtn">Send Daily P&amp;L Email</button>
            <button type="button" class="btn btn-outline-gold btn-sm" id="dlEncBackupBtn">Encrypted Backup</button>
            <button type="button" class="btn btn-sm" id="verifyAuditBtn">Verify Audit Log</button>
          </div>
          <div id="auditVerifyOut" class="small muted hidden"></div>
          <div class="divider" style="border-top:1px solid var(--gold-border);margin:4px 0"></div>
          <div class="serif" style="font-size:15px">Multi-Branch / Franchise Summary Hub</div>
          <div class="row-2">
            <label class="field">Branch ID<input id="brId" value="${esc(s.branch?.branchId || 'main')}"/></label>
            <label class="field">Branch Name<input id="brName" value="${esc(s.branch?.branchName || 'Main Branch')}"/></label>
          </div>
          <div class="row-2">
            <label class="field">Central Hub URL<input id="brHubUrl" value="${esc(s.branch?.centralHubUrl || '')}" placeholder="https://hub.example.com"/></label>
            <label class="field">Hub API Key ${s.branch?.hasHubApiKey ? '<span class="ok">(Saved ✓)</span>' : ''}<input id="brHubKey" type="password" placeholder="${s.branch?.hasHubApiKey ? 'Leave blank to keep' : 'Shared secret'}"/></label>
          </div>
          <label class="check-row"><input id="brIsHub" type="checkbox" ${s.branch?.isCentralHub ? 'checked' : ''}/> Act as Central Franchise Hub (accept read-only branch summaries)</label>
        </div>

        <div class="card stack">
          <div class="serif gold" style="font-size:20px">Restaurant, Receipt Text, GST &amp; UPI</div>
          <div class="row-2">
            <label class="field">Restaurant Name<input id="sName" value="${esc(s.name)}"/></label>
            <label class="field">Phone<input id="sPhone" value="${esc(s.phone)}"/></label>
          </div>
          <label class="field">Tagline (under restaurant name on receipt)<input id="sTagline" value="${esc(s.tagline || '')}" placeholder="Leave blank to hide"/></label>
          <label class="field">Receipt Address<input id="sAddr" value="${esc(s.address)}" placeholder="123 Main Street, Your City"/></label>
          <label class="field">Plus Code / Map Line on Receipt (leave blank to hide)<input id="sPlusCode" value="${esc(s.plusCode || '')}" placeholder="Leave blank to hide"/></label>
          <label class="field">Receipt Greeting / Footer (one line per row)<textarea id="sFooter" rows="2" placeholder="Thank you for dining at My Restaurant!&#10;Visit us again">${esc(s.receiptFooter || '')}</textarea></label>
          <label class="field">Bottom Line after "Visit us again" (leave blank to remove)<input id="sSubFooter" value="${esc(s.receiptSubFooter || '')}" placeholder="Leave blank to remove this line"/></label>
          <div class="row-2">
            <label class="field">UPI ID (Receives Payments)<input id="sUpi" value="${esc(s.upiId)}"/></label>
            <label class="field">UPI Payee Name<input id="sUpiName" value="${esc(s.upiPayeeName)}"/></label>
          </div>
          <div class="info-strip" style="align-items:center">
            <span class="small muted">${state.upiUpdatedAt ? `UPI last pushed: ${istDateShort(state.upiUpdatedAt)} ${istTimeShort(state.upiUpdatedAt)}` : 'Save Settings first, then push UPI to update all phones'}</span>
            <button class="btn btn-ok btn-sm" id="pushUpiBtn" title="Send updated UPI ID &amp; payee name to all phones on next sync">↑ Push UPI to Phones</button>
          </div>
          <div class="row-3">
            <label class="field">Cabin ₹/hr<input id="sCabRate" type="number" value="${esc(s.cabinHourlyRate)}"/></label>
            <label class="field">FSSAI<input id="sFssai" value="${esc(s.fssai)}"/></label>
            <label class="field">GSTIN (hidden if GST OFF)<input id="sGstin" value="${esc(s.gstin)}"/></label>
          </div>
          <div class="row-2">
            <label class="field">CGST (%)<input id="sCgstPct" type="number" step="0.1" min="0" max="28" value="${esc(s.cgstPercent ?? 2.5)}"/></label>
            <label class="field">SGST (%)<input id="sSgstPct" type="number" step="0.1" min="0" max="28" value="${esc(s.sgstPercent ?? 2.5)}"/></label>
          </div>
          <div class="row-2">
            <label class="field">Phone Auto-Sync Interval (seconds, 5–300)<input id="sSyncInt" type="number" min="5" max="300" value="${Number(s.syncIntervalSeconds) || 15}"/></label>
            <label class="field">Preferred Hotel Wi-Fi SSID<input id="sWifiSsid" value="${esc(s.preferredWifiSsid || 'YourWiFi')}"/></label>
          </div>
          <div class="card" style="background:var(--bg-deep);border-color:var(--ok);padding:10px;display:flex;flex-direction:column;gap:8px">
            <div class="serif ok" style="font-size:16px">Customer QR Ordering (2-QR Local Stands)</div>
            <div class="small muted">Extender Wi-Fi QR (Step 1) + Order QR (Step 2) for <strong>Cabin 1–2, Table 1–4 &amp; Parcel / Takeaway</strong>. Outdoor stays counter-only.</div>
            <div class="row-2">
              <label class="field">Extender Wi-Fi Name (SSID)<input id="sGuestSsid" value="${esc(s.guestWifiSsid || 'YourGuestWiFi')}" placeholder="YourGuestWiFi"/></label>
              <label class="field">Extender Wi-Fi Password<input id="sGuestPass" value="${esc(s.guestWifiPassword || '')}" placeholder="Wi-Fi password"/></label>
            </div>
            <label class="field">Order Base URL (Keep hotel PC static IP)<input id="sQrBase" value="${esc(s.qrOrderBaseUrl || 'http://192.168.1.100:8080')}" placeholder="http://192.168.1.100:8080"/></label>
            <button type="button" class="btn btn-ok btn-sm" id="printQrStandsBtn">Open Printable 2-QR Table &amp; Parcel Stands (7)</button>
          </div>
          <div class="small muted" style="margin-top:-4px">Changing Sync Interval updates every connected phone automatically on its next sync. Receipt text &amp; address edits also sync to all phones automatically.</div>
          <label class="check-row"><input id="sAutoTunnel" type="checkbox" ${s.AutoStartMobileTunnel !== false && s.autoStartMobileTunnel !== false ? 'checked' : ''}/> Auto-start 4G/5G Tunnel on launch</label>
          <label class="check-row"><input id="sGstDef" type="checkbox" ${s.gstEnabledByDefault ? 'checked' : ''}/> Enable GST (${Number(s.cgstPercent) + Number(s.sgstPercent)}%) by default (removed from bill when OFF)</label>
          <div class="row-2">
            <button class="btn btn-gold" id="saveSetBtn">Save Settings</button>
            <a class="btn" style="text-align:center;text-decoration:none" href="/api/pos/backup">Download JSON Backup</a>
          </div>
          <label class="field">Restore / Merge JSON Backup<input type="file" id="restoreFileIn" accept=".json,application/json"/></label>
        </div>

        <div class="card stack">
          <div class="serif gold" style="font-size:19px">Admin Password ${usingDefaultPass ? '<span class="badge badge-warn">DEFAULT: admin123</span>' : ''}</div>
          <div class="row-2">
            <label class="field">Current Password<input id="cpOld" type="password" placeholder="Current"/></label>
            <label class="field">New Password<input id="cpNew" type="password" placeholder="Min 4 chars"/></label>
          </div>
          <button class="btn btn-outline-gold" id="changePassBtn">Update Admin Password</button>
        </div>` : `
        <div class="card stack">
          <div class="serif gold" style="font-size:20px">Printer Status (Read-Only)</div>
          <div class="info-strip"><span>Active Printer</span><strong>${esc(s.printer.printerName)} (${esc(s.printer.mode)})</strong></div>
          <div class="info-strip"><span>UPI Receiver</span><strong>${esc(s.upiId)}</strong></div>
          <div class="row-3">
            <button class="btn" id="pTestPreview">Preview</button>
            <button class="btn btn-ok" id="pTestPrintUsb">Print USB</button>
            <button class="btn btn-info" id="pTestPrintBt">Print BT</button>
          </div>
        </div>`}
      </div>
    </div>`;

    el.querySelector('#syncRefreshBtn').onclick = () => loadBootstrap(true).then(() => toast('Refreshed'));
    el.querySelector('#copyUrlBtn').onclick = () => { navigator.clipboard?.writeText(server.primaryUrl); toast(`Copied ${server.primaryUrl}`); };
    el.querySelector('#copyTunnelBtn')?.addEventListener('click', () => { navigator.clipboard?.writeText(tunnel.publicUrl); toast(`Copied ${tunnel.publicUrl}`); });
    el.querySelector('#scanWifiBtn')?.addEventListener('click', async () => {
      wifiScanLoading = true;
      renderSyncAndSettings();
      try {
        const res = await api('/api/pos/wifi-devices');
        scannedWifiDevices = res.devices || [];
        toast(`Found ${scannedWifiDevices.length} device(s) on ${res.wifi || 'Wi-Fi'}`);
      } catch (e) { toast(e.message); }
      wifiScanLoading = false;
      renderSyncAndSettings();
    });
    el.querySelector('#tunnelStartBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/sync/tunnel/start', { method: 'POST' });
        server.tunnel = res.tunnel;
        renderSyncAndSettings();
        toast(res.message || 'Starting mobile tunnel…');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#tunnelStopBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/sync/tunnel/stop', { method: 'POST' });
        server.tunnel = res.tunnel;
        renderSyncAndSettings();
        toast('Mobile tunnel stopped');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#pTestPreview')?.addEventListener('click', () => printJob('test', null, true));
    el.querySelector('#pTestPrintUsb')?.addEventListener('click', () => printJob('test', null, false, false, 'usb-raw'));
    el.querySelector('#pTestPrintBt')?.addEventListener('click', () => printJob('test', null, false, false, 'serial-com'));
    el.querySelector('#pTestPrintNet')?.addEventListener('click', () => printJob('test', null, false, false, 'tcp-9100'));
    el.querySelector('#unlockAdminBtn')?.addEventListener('click', () => openLoginGate(true));

    if (!isAdmin) return;

    el.querySelector('#setMenuSearch').oninput = (e) => { settingsMenuSearch = e.target.value; renderSyncAndSettings(); const inp = el.querySelector('#setMenuSearch'); inp.focus(); inp.setSelectionRange(settingsMenuSearch.length, settingsMenuSearch.length); };
    el.querySelectorAll('[data-medit]').forEach((b) => b.onclick = () => openMenuEditDialog(b.dataset.medit));
    el.querySelectorAll('[data-mtog]').forEach((b) => b.onclick = async () => {
      await api(`/api/pos/menu/${b.dataset.mtog}/toggle`, { method: 'POST', body: JSON.stringify({ available: b.dataset.avail === 'true' }) });
      await loadBootstrap(true);
    });
    const pushCatalogToPhones = async () => {
      try {
        const res = await api('/api/pos/catalog/push', { method: 'POST' });
        await loadBootstrap(true);
        toast(res.message || 'Menu, prices & tables queued for all phones!');
      } catch (e) { toast(e.message); }
    };
    el.querySelector('#pushCatalogBtn')?.addEventListener('click', pushCatalogToPhones);
    el.querySelector('#pushWebMenuBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/pos/web-menu/push', { method: 'POST' });
        await loadBootstrap(true);
        toast(res.message || 'QR webpage menu updated!');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#pushTablesBtn')?.addEventListener('click', pushCatalogToPhones);
    el.querySelector('#pushUpiBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/pos/upi/push', { method: 'POST' });
        await loadBootstrap(true);
        toast(res.message || 'UPI ID queued for all phones!');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#addCatBtn')?.addEventListener('click', () => openCategoryDialog());
    el.querySelector('#addDishBtn').onclick = () => openMenuEditDialog(null);
    el.querySelector('#addSpaceBtn').onclick = () => openSpaceEditDialog(null);
    el.querySelectorAll('[data-sedit]').forEach((b) => b.onclick = () => openSpaceEditDialog(b.dataset.sedit));
    el.querySelector('#printQrStandsBtn')?.addEventListener('click', () => {
      const gSsid = (el.querySelector('#sGuestSsid')?.value || s.guestWifiSsid || 'YourGuestWiFi').trim();
      const gPass = (el.querySelector('#sGuestPass')?.value || s.guestWifiPassword || '');
      const base = (el.querySelector('#sQrBase')?.value || s.qrOrderBaseUrl || 'http://192.168.1.100:8080').trim().replace(/\/+$/, '');
      if (!gSsid) { toast('Enter Extender Wi-Fi Name (SSID) first'); return; }
      const escWifi = (v) => String(v).replace(/([\\;,:"])/g, '\\$1');
      const wifiPayload = `WIFI:T:${gPass ? 'WPA' : 'nopass'};S:${escWifi(gSsid)};P:${escWifi(gPass)};;`;
      const stands = state.spaces.filter((sp) => sp.type === 'cabin' || sp.type === 'table' || sp.type === 'parcel');
      const cards = stands.map((sp) => {
        const isParcel = sp.type === 'parcel';
        const ordUrl = `${base}/order?table=${encodeURIComponent(isParcel ? 'PARCEL' : sp.id)}`;
        const title = isParcel ? 'PARCEL / TAKEAWAY' : sp.name;
        const step2 = isParcel ? 'STEP 2 · PARCEL ORDER' : 'STEP 2 · SCAN TO ORDER';
        const cap2 = isParcel ? 'Pay &amp; collect at counter' : 'Pay after dining';
        const foot = isParcel
          ? '1. Connect Wi-Fi · 2. Place parcel order · 3. Pay &amp; collect at counter'
          : '1. Connect Wi-Fi · 2. Order food · 3. Waiter confirms &amp; serves';
        return `<div class="stand">
          <div class="brand">MY RESTAURANT</div>
          <div class="tbl">${esc(title)}</div>
          <div class="qrs">
            <div class="qbox"><div class="step">STEP 1 · JOIN FREE WI-FI</div>${window.BMQR.toSvg(wifiPayload, 150)}<div class="cap">${esc(gSsid)}${gPass ? `<br>Pass: ${esc(gPass)}` : ''}</div></div>
            <div class="qbox"><div class="step">${step2}</div>${window.BMQR.toSvg(ordUrl, 150)}<div class="cap">${cap2}</div></div>
          </div>
          <div class="foot">${foot}</div>
        </div>`;
      }).join('');
      const fullHtml = `<!doctype html><html><head><meta charset="utf-8"><title>My Restaurant 2-QR Table &amp; Parcel Stands</title>
        <style>*{box-sizing:border-box}body{font-family:Georgia,serif;margin:12px;background:#fff;color:#111}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(360px,1fr));gap:12px}.stand{border:2px solid #b89452;border-radius:12px;padding:10px;text-align:center;page-break-inside:avoid;break-inside:avoid;min-width:0}.brand{font-size:17px;font-weight:700;letter-spacing:1.2px;color:#7a5b1e}.tbl{font-size:20px;font-weight:700;margin:2px 0 8px}.qrs{display:flex;justify-content:center;gap:10px}.qbox{border:1px solid #ddd;border-radius:8px;padding:6px;flex:1;min-width:0;max-width:170px}.qbox svg{width:100%;height:auto;max-width:140px;display:block;margin:0 auto}.step{font-family:system-ui,sans-serif;font-size:9px;font-weight:800;margin-bottom:4px;color:#333}.cap{font-family:system-ui,sans-serif;font-size:10px;margin-top:4px;color:#555;line-height:1.3}.foot{font-family:system-ui,sans-serif;font-size:10px;color:#444;margin-top:8px}@media print{body{margin:8px}.grid{grid-template-columns:1fr 1fr}}</style></head>
        <body><div class="grid">${cards}</div></body></html>`;
      const dlg = $('qrStandsDialog');
      const frame = $('qrStandsFrame');
      frame.srcdoc = fullHtml;
      dlg.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
      $('qrStandsPrintBtn').onclick = () => {
        try { frame.contentWindow.focus(); frame.contentWindow.print(); }
        catch { toast('Click "Save HTML File" to print from your browser.'); }
      };
      $('qrStandsDownloadBtn').onclick = () => {
        const blob = new Blob([fullHtml], { type: 'text/html;charset=utf-8' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = 'Restaurant-2QR-Table-Stands.html';
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1500);
        toast('Saved Restaurant-2QR-Table-Stands.html to Downloads');
      };
      dlg.showModal();
    });
    el.querySelector('#genSyncKeyBtn')?.addEventListener('click', () => {
      const arr = new Uint8Array(24);
      crypto.getRandomValues(arr);
      const key = Array.from(arr, (b) => b.toString(16).padStart(2, '0')).join('');
      const inp = el.querySelector('#ecoSyncKey');
      inp.type = 'text';
      inp.value = key;
      navigator.clipboard?.writeText(key);
      toast('Generated & copied new Sync API Key! Click Save Settings.');
    });
    el.querySelector('#genTotpBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/pos/otp/generate-totp', { method: 'POST' });
        const box = el.querySelector('#totpRevealBox');
        box.classList.remove('hidden');
        box.innerHTML = `<strong class="ok">New TOTP Secret (save this in Authenticator app now — shown once!):</strong><br/>Secret: <code>${esc(res.secret)}</code><br/>URI: <code>${esc(res.otpauthUri)}</code>`;
        toast('TOTP secret generated! Add to Google Authenticator / Authy.');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#genRecCodesBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/pos/auth/recovery-codes/generate', { method: 'POST' });
        const box = el.querySelector('#totpRevealBox');
        box.classList.remove('hidden');
        box.innerHTML = `<strong class="warn">Emergency Recovery Codes (save offline — shown once, single-use!):</strong><br/><code>${(res.codes || []).map(esc).join(' &nbsp;·&nbsp; ')}</code>`;
        toast('Generated 6 single-use recovery codes!');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#emailDailyBtn')?.addEventListener('click', async () => {
      try {
        const res = await api('/api/pos/reports/email-daily', { method: 'POST', body: JSON.stringify({ includeEncryptedBackup: true }) });
        toast(res.message || 'Daily P&L sent!');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#dlEncBackupBtn')?.addEventListener('click', async () => {
      try {
        const pass = el.querySelector('#sBackupPass')?.value.trim() || '';
        const r = await fetch('/api/pos/backup/encrypted', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ passphrase: pass }) });
        if (!r.ok) { const j = await r.json().catch(() => ({})); throw new Error(j.error || 'Encrypted backup failed.'); }
        const blob = await r.blob();
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a'); a.href = url; a.download = 'restaurant-pos-backup.upos.enc'; a.click();
        setTimeout(() => URL.revokeObjectURL(url), 1500);
        toast('Downloaded AES-256-GCM encrypted backup!');
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#verifyAuditBtn')?.addEventListener('click', async () => {
      const out = el.querySelector('#auditVerifyOut');
      try {
        const res = await api('/api/pos/audit/verify');
        out.classList.remove('hidden');
        out.innerHTML = res.valid
          ? `<span class="ok">Audit Chain INTACT ✓ (${res.count} tamper-evident entries verified)</span>`
          : `<span class="danger">Audit Chain BROKEN at seq #${res.brokenAtSeq}!</span>`;
      } catch (e) { toast(e.message); }
    });
    el.querySelector('#saveSetBtn').onclick = async () => {
      const ecoErr = el.querySelector('#ecoErrBox');
      ecoErr?.classList.add('hidden');
      try {
        await api('/api/pos/settings', {
          method: 'PUT',
          body: JSON.stringify({
            name: el.querySelector('#sName').value,
            tagline: el.querySelector('#sTagline').value,
            phone: el.querySelector('#sPhone').value,
            address: el.querySelector('#sAddr').value,
            plusCode: el.querySelector('#sPlusCode').value,
            receiptFooter: el.querySelector('#sFooter').value,
            receiptSubFooter: el.querySelector('#sSubFooter').value,
            upiId: el.querySelector('#sUpi').value,
            upiPayeeName: el.querySelector('#sUpiName').value,
            cabinHourlyRate: Number(el.querySelector('#sCabRate').value) || 300,
            fssai: el.querySelector('#sFssai').value,
            gstin: el.querySelector('#sGstin').value,
            cgstPercent: Math.max(0, Math.min(28, Number(el.querySelector('#sCgstPct').value) || 0)),
            sgstPercent: Math.max(0, Math.min(28, Number(el.querySelector('#sSgstPct').value) || 0)),
            syncIntervalSeconds: Math.min(300, Math.max(5, Number(el.querySelector('#sSyncInt').value) || 15)),
            preferredWifiSsid: el.querySelector('#sWifiSsid').value,
            guestWifiSsid: el.querySelector('#sGuestSsid')?.value || '',
            guestWifiPassword: el.querySelector('#sGuestPass')?.value || '',
            qrOrderBaseUrl: el.querySelector('#sQrBase')?.value || 'http://192.168.1.100:8080',
            autoStartMobileTunnel: el.querySelector('#sAutoTunnel').checked,
            gstEnabledByDefault: el.querySelector('#sGstDef').checked,
            printer: {
              ...s.printer,
              mode: el.querySelector('#pMode').value,
              lineWidth: Number(el.querySelector('#pWidth').value) || 32,
              printerName: el.querySelector('#pName').value,
              comPort: el.querySelector('#pCom').value,
              networkHost: el.querySelector('#pNetHost')?.value.trim() || '',
              networkPort: Number(el.querySelector('#pNetPort')?.value) || 9100,
              openCashDrawer: !!el.querySelector('#pDrawer')?.checked
            },
            ecosystem: {
              mode: el.querySelector('#ecoMode')?.value || 'offline',
              publicDomain: el.querySelector('#ecoDomain')?.value.trim() || '',
              allowedDomains: el.querySelector('#ecoAllowed')?.value.trim() || '',
              allowPublicQrOrders: !!el.querySelector('#ecoAllowQr')?.checked,
              requireSyncApiKeyOnline: el.querySelector('#ecoReqKey')?.checked !== false,
              syncApiKey: el.querySelector('#ecoSyncKey')?.value.trim() || ''
            },
            paymentGateway: {
              enabled: !!el.querySelector('#pgEnabled')?.checked,
              provider: el.querySelector('#pgProvider')?.value || 'none',
              currency: el.querySelector('#pgCurrency')?.value.trim() || 'INR',
              keyId: el.querySelector('#pgKeyId')?.value.trim() || '',
              keySecret: el.querySelector('#pgKeySecret')?.value.trim() || '',
              webhookSecret: el.querySelector('#pgWebhookSecret')?.value.trim() || '',
              requirePrepayForQr: !!el.querySelector('#pgPrepay')?.checked
            },
            otp: {
              enabled: !!el.querySelector('#otpEnabled')?.checked,
              provider: el.querySelector('#otpProvider')?.value || 'none',
              requireOtpOnAdminLogin: !!el.querySelector('#otpAdmin')?.checked,
              requireOtpOnStaffLogin: !!el.querySelector('#otpStaff')?.checked,
              requireOtpOnQrOrder: !!el.querySelector('#otpQr')?.checked,
              requireOtpOnDomainAccess: !!el.querySelector('#otpDomain')?.checked,
              adminOtpMobile: el.querySelector('#otpAdminMobile')?.value.trim() || '',
              adminOtpEmail: el.querySelector('#otpAdminEmail')?.value.trim() || '',
              adminOtpChannel: el.querySelector('#otpAdminChannel')?.value || 'auto',
              apiKey: el.querySelector('#otpApiKey')?.value.trim() || '',
              senderId: el.querySelector('#otpSender')?.value.trim() || '',
              webhookUrl: el.querySelector('#otpWebhook')?.value.trim() || '',
              totpSecret: '',
              smtpHost: el.querySelector('#otpSmtpHost')?.value.trim() || '',
              smtpPort: Number(el.querySelector('#otpSmtpPort')?.value) || 587,
              smtpUser: el.querySelector('#otpSmtpUser')?.value.trim() || '',
              smtpPassword: el.querySelector('#otpSmtpPass')?.value.trim() || '',
              smtpFromEmail: el.querySelector('#otpSmtpFrom')?.value.trim() || '',
              smtpUseSsl: el.querySelector('#otpSmtpSsl')?.checked !== false,
              otpTtlSeconds: 300
            },
            language: el.querySelector('#sLang')?.value || 'en',
            dailyEmailRecipient: el.querySelector('#sDailyEmail')?.value.trim() || '',
            backupEncryptionPassphrase: el.querySelector('#sBackupPass')?.value.trim() || '',
            branch: {
              branchId: el.querySelector('#brId')?.value.trim() || 'main',
              branchName: el.querySelector('#brName')?.value.trim() || 'Main Branch',
              isCentralHub: !!el.querySelector('#brIsHub')?.checked,
              centralHubUrl: el.querySelector('#brHubUrl')?.value.trim() || '',
              hubApiKey: el.querySelector('#brHubKey')?.value.trim() || ''
            }
          })
        });
        await loadBootstrap(true);
        toast('Settings saved!');
      } catch (e) {
        if (ecoErr) { ecoErr.textContent = e.message; ecoErr.classList.remove('hidden'); }
        toast(e.message);
      }
    };
    el.querySelector('#restoreFileIn').onchange = async (e) => {
      const file = e.target.files?.[0]; if (!file) return;
      try {
        const txt = await file.text();
        await api('/api/pos/restore', { method: 'POST', body: txt });
        await loadBootstrap(true); toast('Backup merged safely!');
      } catch (err) { toast(err.message); }
    };
    el.querySelector('#changePassBtn').onclick = async () => {
      try {
        await api('/api/admin/change-password', { method: 'POST', body: JSON.stringify({ currentPassword: el.querySelector('#cpOld').value, newPassword: el.querySelector('#cpNew').value }) });
        await loadBootstrap(true);
        toast('Admin password updated!');
      } catch (e) { toast(e.message); }
    };
  }

  // ==================== GLOBAL WIRE-UP ====================
  function wireStaticControls() {
    document.querySelectorAll('.tab').forEach((b) => b.onclick = () => switchTab(b.dataset.tab));
    document.querySelectorAll('[data-close]').forEach((b) => b.onclick = () => $(b.dataset.close).close());
    $('refreshTopBtn')?.addEventListener('click', async () => {
      const btn = $('refreshTopBtn');
      const oldTxt = btn.textContent;
      btn.disabled = true;
      btn.textContent = '↻ …';
      try {
        await loadBootstrap(true);
        toast('Dashboard refreshed!');
      } catch (e) {
        toast(e.message || 'Refresh failed');
      } finally {
        btn.disabled = false;
        btn.textContent = oldTxt;
      }
    });
    $('syncPill').onclick = () => switchTab('sync');
    $('printerPill').onclick = () => switchTab('sync');
    $('qrTopBtn').onclick = () => {
      const t = activeTab === 'bill' && draft.items.length ? calcTotals(draft.items, draft.discVal, draft.discType, draft.applyGst).grand : 0;
      openQrModal(t, t > 0 ? currentAreaLabel() : 'Counter Payment', t === 0);
    };
    $('staffBtn').onclick = () => openLoginGate(false);
    $('staffSendOtpBtn')?.addEventListener('click', async () => {
      const name = $('userNameInput').value.trim();
      const target = $('staffOtpTargetInput')?.value.trim() || '';
      const hint = $('staffOtpHint');
      try {
        const res = await api('/api/auth/staff-otp/send', { method: 'POST', body: JSON.stringify({ name, target, purpose: 'staff' }) });
        if (hint) hint.textContent = res.message || `OTP sent (${res.targetMasked || ''}).`;
        toast(res.message || 'Staff OTP sent.');
      } catch (err) {
        if (hint) hint.textContent = err.message;
        toast(err.message);
      }
    });
    $('userLoginForm').onsubmit = async (e) => {
      e.preventDefault();
      const v = $('userNameInput').value.trim();
      if (v.length < 2) return;
      const errBox = $('userLoginErr');
      errBox?.classList.add('hidden');
      try {
        await api('/api/auth/login-user', {
          method: 'POST',
          body: JSON.stringify({
            name: v,
            target: $('staffOtpTargetInput')?.value.trim() || null,
            otpCode: $('staffOtpInput')?.value.trim() || null
          })
        });
        staffName = v; userRole = 'user'; isAdmin = false;
        localStorage.setItem('bm_master_staff', v);
        localStorage.setItem('bm_master_role', 'user');
        $('loginDialog').close();
        await loadBootstrap(true);
        toast(`Signed in as User: ${v}`);
      } catch (err) {
        if (errBox) { errBox.textContent = err.message; errBox.classList.remove('hidden'); }
        if ((err.message || '').toLowerCase().includes('otp')) {
          const sw = $('staffOtpWrap');
          if (sw) { sw.classList.remove('hidden'); sw.style.display = 'flex'; }
        }
        toast(err.message);
      }
    };
    $('adminSendOtpBtn')?.addEventListener('click', async () => {
      const ch = $('adminOtpChannel')?.value || 'auto';
      const hint = $('adminOtpHint');
      try {
        const res = await api('/api/auth/otp/send', { method: 'POST', body: JSON.stringify({ channel: ch, purpose: 'admin' }) });
        if (hint) hint.textContent = res.message || `OTP sent to ${res.targetMasked || ch}.`;
        toast(res.message || 'OTP sent.');
      } catch (err) {
        if (hint) hint.textContent = err.message;
        toast(err.message);
      }
    });
    $('adminLoginForm').onsubmit = async (e) => {
      e.preventDefault();
      const name = $('adminNameInput').value.trim() || 'Admin';
      const password = $('adminPassInput').value;
      const otpCode = $('adminOtpInput')?.value.trim() || '';
      const otpChannel = $('adminOtpChannel')?.value || 'auto';
      const errBox = $('adminLoginErr');
      errBox.classList.add('hidden');
      try {
        const res = await api('/api/auth/login-admin', { method: 'POST', body: JSON.stringify({ name, password, otpCode: otpCode || null, otpChannel }) });
        staffName = res.name || name; userRole = 'admin'; isAdmin = true;
        localStorage.setItem('bm_master_staff', staffName);
        localStorage.setItem('bm_master_role', 'admin');
        $('loginDialog').close();
        await loadBootstrap(true);
        if (res.promptSetupOtpContact) {
          switchTab('sync');
          toast('First login done! Add your Master Mobile or Email in Settings to protect future logins with OTP.');
        } else {
          toast(`Admin Master Mode unlocked (${staffName})`);
        }
      } catch (err) {
        if (err.message && (err.message.toLowerCase().includes('otp') || err.message.toLowerCase().includes('authenticator'))) {
          await refreshAuthMeta();
          const ow = $('adminOtpWrap');
          if (ow) { ow.classList.remove('hidden'); ow.style.display = 'flex'; $('adminOtpInput')?.focus(); }
        }
        errBox.textContent = err.message || 'Incorrect Admin password';
        errBox.classList.remove('hidden');
      }
    };
    // Prevent Escape key from bypassing login gate when logged out
    $('loginDialog').addEventListener('cancel', (e) => { if (!userRole) e.preventDefault(); });

    $('menuSearch').oninput = (e) => { menuSearch = e.target.value; renderBilling(); };
    $('openCustomDrinkBtn').onclick = openCustomDrink;
    $('drinkForm').onsubmit = async (e) => {
      e.preventDefault();
      const dn = $('drinkName').value.trim(), dp = Number($('drinkPrice').value), dq = Number($('drinkQty').value) || 1;
      if (!dn || dp <= 0) return;
      adjustDraftItem(`custom-bev-${dn.toLowerCase().replace(/[^a-z0-9]+/g, '-')}-${Math.round(dp)}`, dn, 'Beverage', 'veg', dp, dq);
      if ($('drinkSaveMenu').checked && isAdmin) {
        await api('/api/pos/menu/add', { method: 'POST', body: JSON.stringify({ name: dn, categoryId: 'cat-beverages', diet: 'veg', price: dp, label: 'Regular' }) });
        await loadBootstrap(true);
      } else if ($('drinkSaveMenu').checked && !isAdmin) {
        toast('Drink added to bill (Admin required to save permanently to menu)');
      }
      $('drinkDialog').close();
      toast(`Added ${dq}× ${dn} (${inr(dp)})`);
    };

    $('custPhone').oninput = (e) => { draft.custPhone = e.target.value; };
    $('custName').oninput = (e) => { draft.custName = e.target.value; };
    if ($('custGuests')) $('custGuests').oninput = (e) => { draft.guests = Math.max(1, Number(e.target.value) || 1); };
    $('discVal').oninput = (e) => { draft.discVal = e.target.value; renderBilling(); };
    $('discTypeBtn').onclick = () => { draft.discType = draft.discType === 'flat' ? 'percent' : 'flat'; renderBilling(); };
    $('gstToggleBtn').onclick = () => { draft.applyGst = !draft.applyGst; renderBilling(); };

    $('saveOrderBtn').onclick = () => saveDraftOrder(false).catch((e) => toast(e.message));
    $('runningBillBtn').onclick = () => saveDraftOrder(false, 'running').catch((e) => toast(e.message));
    $('printKotBtn').onclick = async () => {
      try {
        const o = await saveDraftOrder(true, 'running');
        if (o) {
          await printJob('kot', o.id, false, true);
          await loadBootstrap(true);
          const refreshed = state.activeOrders.find((x) => x.id === o.id);
          if (refreshed) { draft.items = JSON.parse(JSON.stringify(refreshed.items || [])); draft.status = refreshed.status; renderBilling(); }
        }
      } catch (e) { toast(e.message); }
    };
    $('printEstBtn').onclick = async () => { try { const o = await saveDraftOrder(true); if (o) printJob('estimate', o.id, false, false, null, false); } catch (e) { toast(e.message); } };
    $('printEstQrBtn')?.addEventListener('click', async () => { try { const o = await saveDraftOrder(true); if (o) printJob('estimate', o.id, false, false, null, true); } catch (e) { toast(e.message); } };
    $('previewEstBtn').onclick = async () => { try { const o = await saveDraftOrder(true); if (o) printJob('estimate', o.id, true, false); } catch (e) { toast(e.message); } };
    $('showQrBtn').onclick = () => {
      const t = calcTotals(draft.items, draft.discVal, draft.discType, draft.applyGst).grand;
      if (t <= 0) { toast('Add dishes first'); return; }
      openQrModal(t, currentAreaLabel(), false);
    };
    $('moveOrderBtn').onclick = async () => {
      if (!draft.items.length) { toast('No order to move'); return; }
      const saved = await saveDraftOrder(true);
      if (saved) openMoveDialogForOrder(saved);
    };
    $('openSettleBtn').onclick = () => openSettleDialog().catch((e) => toast(e.message));
    $('clearOrderBtn').onclick = async () => {
      if ((draft.orderId || draft.items.length) && !confirm('Cancel and remove this order? It will stay deleted across PC & synced phones.')) return;
      if (draft.orderId) await api('/api/pos/orders/clear', { method: 'POST', body: JSON.stringify({ orderId: draft.orderId }) });
      resetDraft();
      await loadBootstrap(true);
      switchTab('floor');
      toast('Order cancelled');
    };

    $('expenseForm').onsubmit = async (e) => {
      e.preventDefault();
      const amt = Number($('expAmount').value);
      if (!amt || amt <= 0) return;
      await api('/api/pos/expenses', {
        method: 'POST',
        body: JSON.stringify({ dateIso: $('expDate').value, category: expCatPick, title: $('expTitle').value.trim() || expCatPick, amount: amt, paymentMode: expModePick, note: $('expNote').value.trim(), staffName: staffName || 'Counter' })
      });
      $('expenseDialog').close();
      await loadBootstrap(true);
      toast(`Logged expense: ${inr(amt)}`);
    };
  }

  // Live background sync poller (picks up phone pushes & tunnel status within 3s!)
  async function pollSyncInfo() {
    try {
      const info = await api('/api/pos/sync-info');
      const prevDev = (server?.connectedDevices || []).map((d) => d.lastSyncMs).join(',');
      const newDev = (info.connectedDevices || []).map((d) => d.lastSyncMs).join(',');
      const prevTun = `${server?.tunnel?.status || ''}|${server?.tunnel?.publicUrl || ''}|${server?.tunnel?.lastError || ''}`;
      const newTun = `${info.tunnel?.status || ''}|${info.tunnel?.publicUrl || ''}|${info.tunnel?.lastError || ''}`;
      server = info;
      updateTopBar();
      if (info.changeSeq !== lastChangeSeq) {
        await loadBootstrap(true);
      } else if (activeTab === 'sync' && (prevDev !== newDev || prevTun !== newTun)) {
        renderSyncAndSettings();
      }
    } catch {}
  }

  async function init() {
    wireStaticControls();
    try {
      await loadBootstrap(false);
      if (!isAdmin && userRole !== 'user') openLoginGate(false);
      setInterval(pollSyncInfo, 3000);
    } catch (e) {
      toast('Master server failed to load: ' + e.message);
    }
  }
  init();
})();
