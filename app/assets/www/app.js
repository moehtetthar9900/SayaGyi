/* SayaGyi — web UI glue (talks to SayaBridge injected by MainActivity) */
(function () {
  const B = window.SayaBridge;
  const $ = (id) => document.getElementById(id);
  const VOICES = [
    { id: 'shoon', name: 'Shoon', tag: 'အမျိုးသမီးအသံ', desc: 'နူးညံ့သာယာ · အမျိုးသမီးအသံ', grad: 'linear-gradient(140deg,#FF8FB1,#FF5C8A)', letter: 'S' },
    { id: 'thazin', name: 'Thazin', tag: 'အမျိုးသမီးအသံ', desc: 'ကြည်လင်ပြတ်သား · အမျိုးသမီးအသံ', grad: 'linear-gradient(140deg,#7DD3FC,#38BDF8)', letter: 'T' },
    { id: 'ko-banyar', name: 'Ko Banyar', tag: 'အမျိုးသားအသံ', desc: 'ရင့်ကျက်တည်ငြိမ် · အမျိုးသားအသံ', grad: 'linear-gradient(140deg,#A78BFA,#7C5CFF)', letter: 'K' },
    { id: 'htet-myat', name: 'Htet Myat', tag: 'အမျိုးသားအသံ', desc: 'ပြတ်သားရွှင်လန်း · အမျိုးသားအသံ', grad: 'linear-gradient(140deg,#34D399,#10B981)', letter: 'H' },
  ];
  const CLONE_GRAD = 'linear-gradient(140deg,#FF8FB1,#FF5C8A)';
  const VIP_NAMES = {
    'vip-eaindra-lay': 'Eaindra Lay', 'vip-hla-gyi': 'Hla Gyi', 'vip-hnin-lay': 'Hnin Lay', 'vip-htet-gyi': 'Htet Gyi',
    'vip-kar-kar': 'Kar Kar', 'vip-khin-lay': 'Khin Lay', 'vip-kyaw-kyaw': 'Kyaw Kyaw', 'vip-lwin-lwin': 'Lwin Lwin',
    'vip-maung-maung': 'Maung Maung', 'vip-meelay': 'MeeLay', 'vip-nadi-lay': 'Nadi Lay', 'vip-nandar-lay': 'Nandar Lay',
    'vip-nyi-nyi': 'Nyi Nyi', 'vip-paing-paing': 'Paing Paing', 'vip-sein-gyi': 'Sein Gyi', 'vip-shoon-lay': 'Shoon Lay',
    'vip-thandar-lay': 'Thandar Lay', 'vip-thar-lay': 'Thar Lay', 'vip-thazin-lay': 'Thazin Lay', 'vip-theint-lay': 'Theint Lay',
    'vip-thiri-lay': 'Thiri Lay', 'vip-yoon-lay': 'Yoon Lay', 'vip-zaw-nyein': 'Zaw Nyein', 'vip-zaw-zaw': 'Zaw Zaw',
  };
  const VIP_GRADS = ['linear-gradient(140deg,#FF8FB1,#FF5C8A)', 'linear-gradient(140deg,#7DD3FC,#38BDF8)', 'linear-gradient(140deg,#A78BFA,#7C5CFF)', 'linear-gradient(140deg,#34D399,#10B981)', 'linear-gradient(140deg,#FBBF24,#F59E0B)'];
  function isVip(id) { return String(id || '').indexOf('vip-') === 0; }
  function vipInfo(id) {
    const i = vipVoices.findIndex((v) => v.id === id);
    const v = vipVoices[i] || { id, baseVoice: 'shoon' };
    const name = VIP_NAMES[id] || id;
    const base = voiceById(v.baseVoice);
    return { id, name, baseVoice: v.baseVoice, baseName: base.name, grad: VIP_GRADS[(i < 0 ? 0 : i) % VIP_GRADS.length], letter: (name || 'V').trim().charAt(0).toUpperCase() };
  }
  function voiceInfo(id) {
    if (isVip(id)) return vipInfo(id);
    const v = voiceById(id);
    return { id: v.id, name: v.name, desc: v.desc, grad: v.grad, letter: v.letter, baseVoice: v.id, baseName: v.name };
  }
  function voiceById(id) { return VOICES.find((v) => v.id === id) || VOICES[0]; }
  const SAMPLES = [
    'မင်္ဂလာပါ။ ဒီနေ့ ရာသီဥတု သာယာပါတယ်။',
    'ကျွန်တော် မြန်မာစကား ပြောနိုင်တဲ့ အသံအက်ပ်ကို သုံးနေပါတယ်။',
    'ကျေးဇူးတင်ပါတယ်။ နောက်မှ ပြန်တွေ့ကြမယ်။',
  ];

  let cfg = {};
  let models = [];
  let clones = [];
  let vipVoices = [];
  let activeClone = null;
  let voice = 'shoon';
  let tab = 'tts';
  let editing = null;       // profile being tuned
  let pick = null;          // voice picker pending choice: {kind:'base'|'clone', id}
  let sttRecording = false;
  let cloneRecording = false;
  let lastSttText = '';
  let lastRecorded = null;  // {seconds}

  // ------------------------------------------------------------------ toast
  let toastTimer = null;
  function toast(msg) {
    const t = $('toast');
    t.textContent = msg;
    t.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => t.classList.add('hidden'), 2200);
  }

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    }[c]));
  }

  // ------------------------------------------------------------------ boot
  function boot() {
    cfg = JSON.parse(B.getConfig());
    voice = cfg.ttsVoice || 'shoon';
    try { vipVoices = JSON.parse(B.listVipVoices() || '[]'); } catch (e) { vipVoices = []; }
    refreshModels();
    refreshClones();
    renderSamples();
    renderSettings();
    setStatus('အသံအင်ဂျင် အဆင်သင့်');
    setTimeout(warmCurrent, 350);
    $('ttsText').value = localStorage.getItem('sg_text') || '';
    updateCharCount();
    $('ttsText').addEventListener('input', () => {
      localStorage.setItem('sg_text', $('ttsText').value);
      updateCharCount();
    });
  }

  function refreshModels() {
    const r = JSON.parse(B.listModels());
    models = r.models || [];
    renderModels();
    renderVoiceSelector();
    renderBaseVoices();
  }

  function modelById(id) { return models.find((m) => m.id === id); }

  // ------------------------------------------------------------------ tabs
  function selectTab(name) {
    tab = name;
    document.querySelectorAll('#tabs button').forEach((x) => x.classList.toggle('on', x.dataset.tab === name));
    document.querySelectorAll('.page').forEach((p) => p.classList.toggle('on', p.id === 'page-' + name));
    const m = document.querySelector('main');
    if (m) m.scrollTop = 0;
  }
  document.querySelectorAll('#tabs button').forEach((b) => {
    b.addEventListener('click', () => selectTab(b.dataset.tab));
  });

  function updateCharCount() {
    const el = $('charCount');
    if (el) el.textContent = ($('ttsText').value.length) + ' / 500';
  }

  // ------------------------------------------------------------------ TTS
  function renderVoiceSelector() {
    const av = $('vpAv'), nm = $('vpName'), sub = $('vpSub');
    if (!av) return;
    if (activeClone) {
      const base = voiceById(activeClone.baseVoice || voice);
      av.textContent = (activeClone.name || '?').trim().charAt(0).toUpperCase();
      av.style.background = CLONE_GRAD;
      nm.textContent = activeClone.name;
      sub.textContent = 'ငါ့အသံပုံစံ · ' + base.name + ' မှ ချိန်ညှိထား';
    } else {
      const v = voiceInfo(voice);
      av.textContent = v.letter;
      av.style.background = v.grad;
      nm.textContent = v.name;
      sub.textContent = isVip(voice) ? ('VIP · OpenVoice V2 · ' + v.baseName) : v.desc;
    }
    const hint = $('ttsModeHint');
    if (activeClone) {
      hint.textContent = `"${activeClone.name}" အသံဖြင့် ဖတ်ပြမည် (${activeClone.baseVoice} + ချိန်ညှိမှု)`;
    } else if (isVip(voice)) {
      const v = vipInfo(voice);
      hint.textContent = `VIP အသံ (${v.name}) — Nara ${v.baseName} + OpenVoice tone conversion ဖြင့် ဖတ်ပြမည်`;
    } else {
      hint.textContent = 'ရွေးထားသော Nara အသံဖြင့် ဖတ်ပြမည် — "အသံ" ကို နှိပ်ပြီး လဲနိုင်သည်';
    }
  }

  // ------------------------------------------------------------------ voice picker
  function currentPickKey() {
    return activeClone ? 'clone:' + activeClone.id : 'base:' + voice;
  }
  function pickKey(p) { return p ? p.kind + ':' + p.id : ''; }

  function openVoicePicker() {
    pick = activeClone ? { kind: 'clone', id: activeClone.id } : { kind: 'base', id: voice };
    renderVoiceList();
    openSheet('sheetVoice');
    setTimeout(() => { warmPickerPreviews(); warmVipEngine(); }, 60);
  }

  const PREVIEW_TEXT = 'ဒီအသံကို နားထောင်ကြည့်ပါ။';
  function clonePreviewKey(p) {
    return 'clone:' + p.id + ':' + Number(p.semitones || 0).toFixed(2) + ':' + Number(p.brightnessDb || 0).toFixed(2) + ':' + Number(p.speed || 1).toFixed(3);
  }
  // Warm the current voice model + its preview cache in the background (v1.4: no long wait before audio).
  function warmCurrent() {
    try {
      if (activeClone) {
        const base = activeClone.baseVoice || voice;
        B.warmupTts(base);
        B.warmPreview(clonePreviewKey(activeClone), PREVIEW_TEXT, base, JSON.stringify(activeClone));
      } else {
        B.warmupTts(voice);
        B.warmPreview('base:' + voice, PREVIEW_TEXT, voice, '');
      }
    } catch (e) {}
  }
  function warmPickerPreviews() {
    try {
      const ordered = VOICES.filter((v) => v.id !== voice).concat(VOICES.filter((v) => v.id === voice));
      ordered.forEach((v) => {
        const m = modelById('tts-' + v.id);
        if (m && m.installed) B.warmPreview('base:' + v.id, PREVIEW_TEXT, v.id, '');
      });
      clones.forEach((p) => {
        const baseM = modelById('tts-' + (p.baseVoice || 'shoon'));
        if (baseM && baseM.installed) B.warmPreview(clonePreviewKey(p), PREVIEW_TEXT, p.baseVoice || 'shoon', JSON.stringify(p));
      });
      if (isVip(voice)) B.warmPreview('base:' + voice, PREVIEW_TEXT, voice, '');
    } catch (e) {}
  }
  // Load the VIP engine (OpenVoice converter) once in the background when the picker opens,
  // so the first VIP preview does not pay the engine-load + first-run cost.
  function warmVipEngine() {
    try {
      if (!vipVoices.length) return;
      const usable = vipVoices.find((vv) => {
        const m = modelById('tts-' + vv.baseVoice);
        return m && m.installed;
      });
      if (usable) B.warmupTts(usable.id);
    } catch (e) {}
  }
  const ICON_PLAY = '<svg width="10" height="10" viewBox="0 0 12 12" fill="currentColor"><path d="M3 1.8c0-.6.6-.9 1.1-.6l6 3.9c.5.3.5 1 0 1.3l-6 3.9c-.5.3-1.1 0-1.1-.6V1.8z"/></svg>';
  const ICON_STOP = '<svg width="10" height="10" viewBox="0 0 12 12" fill="currentColor"><rect x="2" y="2" width="8" height="8" rx="2"/></svg>';
  let previewKey = null;
  let previewStart = 0;

  function prevInner(on) {
    return on ? ICON_STOP + ' ရပ်မည်' : ICON_PLAY + ' နားထောင်ကြည့်';
  }
  function updatePreviewUI() {
    document.querySelectorAll('#voiceList .vprev').forEach((el) => {
      const on = el.dataset.key === previewKey;
      el.classList.toggle('on', on);
      el.innerHTML = prevInner(on);
    });
  }
  function stopPreview() {
    if (!previewKey) return;
    try { B.stopSpeak(); } catch (e) {}
    previewKey = null;
    updatePreviewUI();
    setTtsStatus('');
  }
  function togglePreview(key, speak) {
    if (previewKey === key) {
      try { B.stopSpeak(); } catch (e) {}
      previewKey = null;
      updatePreviewUI();
      setTtsStatus('');
      return;
    }
    try { B.stopSpeak(); } catch (e) {}
    previewKey = key;
    previewStart = Date.now();
    updatePreviewUI();
    speak();
  }

  function renderVoiceList() {
    const wrap = $('voiceList');
    wrap.innerHTML = '';
    const selKey = pickKey(pick);

    const sec1 = document.createElement('div');
    sec1.className = 'vsec';
    sec1.textContent = 'အခြေခံအသံများ — Nara Mini v1';
    wrap.appendChild(sec1);

    VOICES.forEach((v) => {
      const m = modelById('tts-' + v.id);
      const installed = !!(m && m.installed);
      const key = 'base:' + v.id;
      const pvOn = previewKey === key;
      const el = document.createElement('div');
      el.setAttribute('role', 'button');
      el.tabIndex = 0;
      el.className = 'vrow' + (selKey === key ? ' on' : '') + (installed ? '' : ' off');
      el.dataset.voice = v.id;
      el.innerHTML = `
        <span class="av" style="background:${v.grad}">${esc(v.letter)}</span>
        <span class="vt">
          <b>${esc(v.name)}</b>
          <small>${installed ? esc(v.desc) : 'မထည့်ရသေးပါ — မော်ဒယ်များမှ ဒေါင်းလုဒ်လုပ်ပါ'}</small>
          ${installed ? `<span class="vprev${pvOn ? ' on' : ''}" data-key="${key}" role="button" aria-label="နားထောင်ကြည့်">${prevInner(pvOn)}</span>` : ''}
        </span>
        <span class="rd"><svg width="13" height="13" viewBox="0 0 14 14" fill="none"><path d="M2.5 7.4l3 3 6-6.6" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg></span>`;
      el.addEventListener('click', () => {
        if (!installed) {
          toast(v.name + ' မော်ဒယ် မထည့်ရသေးပါ — မော်ဒယ်များမှ ဒေါင်းလုဒ်လုပ်ပါ');
          closeSheets();
          openSheet('sheetModels');
          return;
        }
        if (previewKey && previewKey !== key) stopPreview();
        pick = { kind: 'base', id: v.id };
        renderVoiceList();
        updateConfirm();
      });
      const pv = el.querySelector('.vprev');
      if (pv) pv.addEventListener('click', (ev) => {
        ev.stopPropagation();
        togglePreview(key, () => B.previewSpeak(key, PREVIEW_TEXT, v.id, ''));
      });
      wrap.appendChild(el);
    });

    if (vipVoices.length) {
      const secV = document.createElement('div');
      secV.className = 'vsec';
      secV.textContent = 'VIP အသံများ — OpenVoice V2 (' + vipVoices.length + ' ခု)';
      wrap.appendChild(secV);
      vipVoices.forEach((vv) => {
        const info = vipInfo(vv.id);
        const baseM = modelById('tts-' + info.baseVoice);
        const installed = !!(baseM && baseM.installed);
        const key = 'base:' + vv.id;
        const pvOn = previewKey === key;
        const el = document.createElement('div');
        el.setAttribute('role', 'button');
        el.tabIndex = 0;
        el.className = 'vrow' + (selKey === key ? ' on' : '') + (installed ? '' : ' off');
        el.dataset.voice = vv.id;
        el.innerHTML = `
          <span class="av" style="background:${info.grad}">${esc(info.letter)}</span>
          <span class="vt">
            <b>${esc(info.name)} <span class="vipbadge">VIP</span></b>
            <small>${installed ? ('OpenVoice tone · base ' + esc(info.baseName)) : (esc(info.baseName) + ' မော်ဒယ် မထည့်ရသေးပါ — မော်ဒယ်များမှ ဒေါင်းလုဒ်လုပ်ပါ')}</small>
            ${installed ? `<span class="vprev${pvOn ? ' on' : ''}" data-key="${key}" role="button" aria-label="နားထောင်ကြည့်">${prevInner(pvOn)}</span>` : ''}
          </span>
          <span class="rd"><svg width="13" height="13" viewBox="0 0 14 14" fill="none"><path d="M2.5 7.4l3 3 6-6.6" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg></span>`;
        el.addEventListener('click', () => {
          if (!installed) {
            toast(info.baseName + ' (base) မော်ဒယ် မထည့်ရသေးပါ — VIP အသံအတွက် လိုအပ်သည်');
            closeSheets();
            openSheet('sheetModels');
            return;
          }
          if (previewKey && previewKey !== key) stopPreview();
          pick = { kind: 'base', id: vv.id };
          renderVoiceList();
          updateConfirm();
        });
        const pv = el.querySelector('.vprev');
        if (pv) pv.addEventListener('click', (ev) => {
          ev.stopPropagation();
          togglePreview(key, () => B.previewSpeak(key, PREVIEW_TEXT, vv.id, ''));
        });
        wrap.appendChild(el);
      });
    }

    if (clones.length) {
      const sec2 = document.createElement('div');
      sec2.className = 'vsec';
      sec2.textContent = 'ငါ့အသံပုံစံများ';
      wrap.appendChild(sec2);
      clones.forEach((p) => {
        const key = 'clone:' + p.id;
        const pvOn = previewKey === key;
        const el = document.createElement('div');
        el.setAttribute('role', 'button');
        el.tabIndex = 0;
        el.className = 'vrow' + (selKey === key ? ' on' : '');
        el.dataset.voice = key;
        const base = voiceById(p.baseVoice || 'shoon');
        el.innerHTML = `
          <span class="av" style="background:${CLONE_GRAD}">${esc((p.name || '?').trim().charAt(0).toUpperCase())}</span>
          <span class="vt">
            <b>${esc(p.name)}</b>
            <small>${esc(base.name)} + ${Number(p.semitones).toFixed(1)} st · ${Number(p.brightnessDb).toFixed(1)} dB · ${Number(p.speed).toFixed(2)}×</small>
            <span class="vprev${pvOn ? ' on' : ''}" data-key="${key}" role="button" aria-label="နားထောင်ကြည့်">${prevInner(pvOn)}</span>
          </span>
          <span class="rd"><svg width="13" height="13" viewBox="0 0 14 14" fill="none"><path d="M2.5 7.4l3 3 6-6.6" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg></span>`;
        el.addEventListener('click', () => {
          if (previewKey && previewKey !== key) stopPreview();
          pick = { kind: 'clone', id: p.id };
          renderVoiceList();
          updateConfirm();
        });
        const pv = el.querySelector('.vprev');
        if (pv) pv.addEventListener('click', (ev) => {
          ev.stopPropagation();
          togglePreview(key, () => B.previewSpeak(clonePreviewKey(p), PREVIEW_TEXT, p.baseVoice || 'shoon', JSON.stringify(p)));
        });
        wrap.appendChild(el);
      });
    }

    const add = document.createElement('button');
    add.type = 'button';
    add.className = 'vrow add';
    add.innerHTML = '<svg width="14" height="14" viewBox="0 0 14 14" fill="none"><path d="M7 2.5v9M2.5 7h9" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg> ငါ့အသံအသစ် ဖန်တီးမည်';
    add.addEventListener('click', () => {
      stopPreview();
      closeSheets();
      selectTab('clone');
    });
    wrap.appendChild(add);

    updateConfirm();
  }

  function updateConfirm() {
    const btn = $('btnVoiceConfirm');
    if (!btn) return;
    const same = pickKey(pick) === currentPickKey();
    btn.disabled = !pick || same;
    btn.textContent = same ? 'လက်ရှိအသံ ဖြစ်နေသည်' : 'အတည်ပြုမည်';
  }

  function confirmVoicePick() {
    if (!pick) return;
    if (pick.kind === 'base') {
      const v = voiceInfo(pick.id);
      voice = v.id;
      B.saveConfig(JSON.stringify({ ttsVoice: voice }));
      cfg.ttsVoice = voice;
      if (activeClone) { B.setActiveClone(''); activeClone = null; }
      toast('အသံ — ' + v.name + ' ကို ရွေးပြီးပါပြီ');
    } else {
      const p = clones.find((c) => c.id === pick.id);
      if (!p) { closeSheets(); return; }
      if (p.baseVoice) { voice = p.baseVoice; B.saveConfig(JSON.stringify({ ttsVoice: voice })); cfg.ttsVoice = voice; }
      B.setActiveClone(p.id);
      toast('အသံ — ' + p.name + ' ကို ရွေးပြီးပါပြီ');
    }
    closeSheets();
    refreshClones();
    setTimeout(warmCurrent, 120);
  }

  function renderSamples() {
    const wrap = $('samples');
    wrap.innerHTML = '';
    const labels = ['နှုတ်ဆက်စကား', 'မိတ်ဆက်', 'ကျေးဇူးတင်စကား'];
    SAMPLES.forEach((s, i) => {
      const el = document.createElement('button');
      el.className = 'idea i' + ((i % 3) + 1);
      el.innerHTML = `<small>${esc(labels[i] || 'နမူနာ')}</small>${esc(s)}`;
      el.addEventListener('click', () => {
        $('ttsText').value = s;
        localStorage.setItem('sg_text', s);
        updateCharCount();
      });
      wrap.appendChild(el);
    });
  }

  function setTtsStatus(t, err) {
    const el = $('ttsStatus');
    el.textContent = t || '';
    el.classList.toggle('err', !!err);
  }

  $('btnSpeak').addEventListener('click', () => {
    const text = $('ttsText').value.trim();
    if (!text) { toast('စာသား ရေးပါ'); return; }
    if (activeClone) {
      B.speakClone(text, voice, JSON.stringify(activeClone));
    } else {
      B.speakWithVoice(text, voice);
    }
    setTtsStatus('ပြင်ဆင်နေသည်…');
  });
  $('btnStop').addEventListener('click', () => { B.stopSpeak(); setTtsStatus('ရပ်လိုက်ပြီ'); });

  // Download the spoken text as a WAV file (saved to Download/SayaGyi/).
  let exporting = false;
  function setExporting(on) {
    exporting = on;
    const b = $('btnDownload');
    if (b) { b.disabled = on; b.classList.toggle('busy', on); }
  }
  $('btnDownload').addEventListener('click', () => {
    const text = $('ttsText').value.trim();
    if (!text) { toast('စာသား ရေးပါ'); return; }
    if (exporting) { toast('အသံဖိုင် ပြင်ဆင်နေဆဲပါ'); return; }
    stopPreview();
    setExporting(true);
    setTtsStatus('အသံဖိုင် ပြင်ဆင်နေသည်…');
    if (activeClone) {
      B.exportSpeech(text, voice, JSON.stringify(activeClone), activeClone.name || voiceInfo(voice).name);
    } else {
      B.exportSpeech(text, voice, '', voiceInfo(voice).name);
    }
  });

  // ------------------------------------------------------------------ STT
  function renderBars(el, level) {
    const bars = el.children;
    const norm = Math.min(1, Math.max(0, (level || 0) / 6000));
    for (let i = 0; i < bars.length; i++) {
      const base = Math.sin((Date.now() / 90) + i * 0.9) * 0.25 + 0.45;
      const h = 6 + Math.round(28 * Math.min(1, norm * (0.5 + base)));
      bars[i].style.height = h + 'px';
    }
  }
  function buildBars(el, n) {
    el.innerHTML = '';
    for (let i = 0; i < n; i++) el.appendChild(document.createElement('i'));
  }
  buildBars($('sttBars'), 12);
  buildBars($('cloneBars'), 12);

  // STT — press & hold to record, release to stop and transcribe
  let sttPressing = false;
  const micBtn = $('btnMic');
  function sttPressStart(ev) {
    if (ev) ev.preventDefault();
    if (sttPressing || sttRecording) return;
    sttPressing = true;
    lastSttText = '';
    $('sttText').textContent = '…';
    micBtn.classList.add('rec');
    setSttState('နားထောင်နေသည်…');
    $('sttHint').textContent = 'လွှတ်လိုက်ရင် ရပ်ပြီး စာသားထုတ်မည်';
    B.startListening();
  }
  function sttPressEnd() {
    if (!sttPressing) return;
    sttPressing = false;
    B.stopListening();
  }
  micBtn.addEventListener('pointerdown', sttPressStart);
  window.addEventListener('pointerup', sttPressEnd);
  window.addEventListener('pointercancel', sttPressEnd);
  micBtn.addEventListener('contextmenu', (e) => e.preventDefault());
  $('btnSttCopy').addEventListener('click', () => {
    if (!lastSttText) { toast('စာသား မရှိသေးပါ'); return; }
    if (navigator.clipboard) navigator.clipboard.writeText(lastSttText).then(() => toast('Copy လုပ်ပြီး'), () => toast('Copy မရပါ'));
  });
  $('btnSttSpeak').addEventListener('click', () => {
    const t = lastSttText || $('sttText').textContent.trim();
    if (!t || t === '—') { toast('စာသား မရှိသေးပါ'); return; }
    if (activeClone) B.speakClone(t, voice, JSON.stringify(activeClone));
    else B.speakWithVoice(t, voice);
    toast('ဖတ်ပြနေသည်…');
  });

  // ------------------------------------------------------------------ MY VOICE
  function refreshClones() {
    try { clones = JSON.parse(B.listClones()); } catch (e) { clones = []; }
    try {
      const a = B.getActiveClone();
      activeClone = a ? JSON.parse(a) : null;
    } catch (e) { activeClone = null; }
    renderClones();
    renderVoiceSelector();
    if (pick) renderVoiceList();
  }

  function renderBaseVoices() {
    const sel = $('cloneBase');
    const cur = sel.value || voice;
    sel.innerHTML = '';
    VOICES.forEach((v) => {
      const m = modelById('tts-' + v.id);
      const o = document.createElement('option');
      o.value = v.id;
      o.textContent = v.name + (m && m.installed ? '' : ' (မထည့်ရသေး)');
      sel.appendChild(o);
    });
    if (VOICES.some((v) => v.id === cur)) sel.value = cur;
  }

  function renderClones() {
    const wrap = $('cloneList');
    const cnt = $('cloneCount');
    if (cnt) cnt.textContent = clones.length ? clones.length + ' ခု' : '';
    if (!clones.length) { wrap.innerHTML = '<div class="muted">မရှိသေးပါ — အပေါ်မှ နမူနာအသံ ဖမ်းပြီး အသံပုံစံ ဖန်တီးပါ</div>'; return; }
    wrap.innerHTML = '';
    clones.forEach((p) => {
      const on = activeClone && activeClone.id === p.id;
      const el = document.createElement('div');
      el.className = 'profile' + (on ? ' on' : '');
      el.innerHTML = `
        <div class="pname">${esc(p.name)} ${on ? '· <span style="color:#7cc4ff">အသုံးပြုနေသည်</span>' : ''}</div>
        <div class="pmeta">F0 ${Math.round(p.userF0)} Hz · semitones ${Number(p.semitones).toFixed(1)} ·
          brightness ${Number(p.brightnessDb).toFixed(1)} dB · speed ${Number(p.speed).toFixed(2)} · ${esc(p.baseVoice)}</div>
        <div class="pactions">
          <button class="btn small ${on ? '' : 'primary'}" data-act="use">${on ? 'ပိတ်မည်' : 'သုံးမည်'}</button>
          <button class="btn small" data-act="test">စမ်းမည်</button>
          <button class="btn small" data-act="tune">ချိန်ညှိ</button>
          <button class="btn small danger" data-act="del">ဖျက်</button>
        </div>`;
      el.querySelector('[data-act="use"]').addEventListener('click', () => {
        if (on) { B.setActiveClone(''); toast('ငါ့အသံ ပိတ်လိုက်ပြီ'); }
        else { B.setActiveClone(p.id); toast('"' + p.name + '" ကို ရွေးပြီး'); }
        refreshClones();
      });
      el.querySelector('[data-act="test"]').addEventListener('click', () => {
        const text = ($('ttsText').value || '').trim() || 'မင်္ဂလာပါ။ ဒီအသံက ကျွန်တော့်ရဲ့ ကိုယ်ပိုင်အသံ ဖြစ်ပါတယ်။';
        B.speakClone(text, p.baseVoice || voice, JSON.stringify(p));
        toast('စမ်းဖတ်ပြနေသည်…');
      });
      el.querySelector('[data-act="tune"]').addEventListener('click', () => openTune(p));
      el.querySelector('[data-act="del"]').addEventListener('click', () => {
        B.deleteClone(p.id);
        refreshClones();
        toast('ဖျက်လိုက်ပြီ');
      });
      wrap.appendChild(el);
    });
  }

  function openTune(p) {
    editing = JSON.parse(JSON.stringify(p));
    $('tuneCard').classList.remove('hidden');
    $('tuneName').textContent = p.name;
    $('sSemi').value = p.semitones;
    $('sBright').value = p.brightnessDb;
    $('sSpeed').value = p.speed || 1;
    syncTuneLabels();
    $('tuneCard').scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }
  function syncTuneLabels() {
    $('vSemi').textContent = Number($('sSemi').value).toFixed(1);
    $('vBright').textContent = Number($('sBright').value).toFixed(1);
    $('vSpeed').textContent = Number($('sSpeed').value).toFixed(2);
    if (editing) {
      editing.semitones = Number($('sSemi').value);
      editing.brightnessDb = Number($('sBright').value);
      editing.speed = Number($('sSpeed').value);
    }
  }
  function bindRange(el) {
    if (!el) return;
    const fill = () => {
      const min = Number(el.min), max = Number(el.max), v = Number(el.value);
      const pct = max > min ? ((v - min) / (max - min)) * 100 : 0;
      el.style.setProperty('--p', pct.toFixed(1) + '%');
    };
    el.addEventListener('input', fill);
    el.addEventListener('change', fill);
    fill();
  }
  ['sSemi', 'sBright', 'sSpeed'].forEach((id) => {
    $(id).addEventListener('input', syncTuneLabels);
    bindRange($(id));
  });
  $('btnTuneTest').addEventListener('click', () => {
    if (!editing) return;
    const text = ($('ttsText').value || '').trim() || 'မင်္ဂလာပါ။ ဒီအသံက ကျွန်တော့်ရဲ့ ကိုယ်ပိုင်အသံ ဖြစ်ပါတယ်။';
    B.speakClone(text, editing.baseVoice || voice, JSON.stringify(editing));
    toast('စမ်းဖတ်ပြနေသည်…');
  });
  $('btnTuneSave').addEventListener('click', () => {
    if (!editing) return;
    syncTuneLabels();
    B.saveClone(JSON.stringify(editing));
    B.setActiveClone(editing.id);
    $('tuneCard').classList.add('hidden');
    editing = null;
    refreshClones();
    toast('သိမ်းပြီး');
  });

  $('btnCloneRec').addEventListener('click', () => {
    if (cloneRecording) { B.cloneStop(); return; }
    $('cloneHint').textContent = 'ဖမ်းယူနေသည်… စာကြောင်းကို ရှင်းရှင်းလင်းလင်း ဖတ်ပါ';
    $('btnCloneStop').disabled = false;
    $('btnCloneCancel').disabled = false;
    $('cloneBuildCard').classList.add('hidden');
    B.cloneStart();
  });
  $('btnCloneStop').addEventListener('click', () => B.cloneStop());
  $('btnCloneCancel').addEventListener('click', () => {
    B.cloneCancel();
    $('cloneHint').textContent = 'ပယ်ဖျက်လိုက်ပြီ';
    $('btnCloneStop').disabled = true;
    $('btnCloneCancel').disabled = true;
    $('btnCloneRec').classList.remove('rec');
    cloneRecording = false;
  });
  $('btnCloneBuild').addEventListener('click', () => {
    const name = $('cloneName').value.trim() || 'ငါ့အသံ';
    const base = $('cloneBase').value || voice;
    $('cloneBuildStatus').textContent = 'ခွဲခြမ်းစိတ်ဖြာနေသည်…';
    $('cloneBuildStatus').classList.remove('err');
    B.cloneBuild(name, base);
  });

  // ------------------------------------------------------------------ models sheet
  function fmtMB(b) { return (b / 1048576).toFixed(0) + ' MB'; }
  function renderModels() {
    const body = $('modelsBody');
    const groups = [
      { kind: 'tts', title: 'မြန်မာအသံ (TTS) — Nara Mini v1' },
      { kind: 'asr', title: 'အသံမှတ်သား (STT) — Whisper' },
    ];
    body.innerHTML = '';
    const note = document.createElement('div');
    note.className = 'tiny';
    note.style.margin = '2px 0 6px';
    note.textContent = 'VIP အသံ ၂၄ ခု (OpenVoice V2) — app ထဲ ပါပြီးသား (၃၂ MB)။ base အသံ Shoon / Ko Banyar ထည့်ထားရင် VIP အသံများ အလုပ်လုပ်မည်။';
    body.appendChild(note);
    groups.forEach((g) => {
      const h = document.createElement('div');
      h.className = 'tiny';
      h.style.margin = '10px 0 2px';
      h.textContent = g.title;
      body.appendChild(h);
      models.filter((m) => m.kind === g.kind).forEach((m) => {
        const el = document.createElement('div');
        el.className = 'model';
        el.id = 'model-' + m.id;
        el.innerHTML = `
          <div class="mt">
            <div class="mn">${esc(m.label)} ${m.recommended ? '<span class="tag">အကြံပြု</span>' : ''}</div>
            <div class="md">${esc(m.desc)} · ${fmtMB(m.size)}</div>
            <div class="pbar hidden"><i></i></div>
          </div>
          <div class="ma"></div>`;
        const act = el.querySelector('.ma');
        const btn = document.createElement('button');
        btn.className = 'btn small ' + (m.installed ? '' : 'primary');
        btn.textContent = m.installed ? 'ဖျက်' : '⬇ ဒေါင်းလုဒ်';
        btn.addEventListener('click', () => {
          if (m.installed) { B.deleteModel(m.id); toast('ဖျက်လိုက်ပြီ'); }
          else { B.downloadModel(m.id); toast('ဒေါင်းလုဒ် စတင်သည်…'); }
        });
        act.appendChild(btn);
        body.appendChild(el);
      });
    });
  }

  // ------------------------------------------------------------------ settings sheet
  function renderSettings() {
    const body = $('settingsBody');
    const info = JSON.parse(B.deviceInfo());
    body.innerHTML = `
      <div class="card">
        <h3>အသံထွက်ရှိန်နှုန်း (threads)</h3>
        <div class="slabel"><span>CPU threads</span><span id="vThreads">${cfg.threads || 4}</span></div>
        <input id="sThreads" class="slider" type="range" min="1" max="${Math.max(4, info.cores || 4)}" step="1" value="${cfg.threads || 4}" />
        <div class="tiny">စက်ရဲ့ core ${info.cores} ခု · RAM ${info.totalMemMB} MB · နေရာလွတ် ${info.freeMB} MB · ${esc(info.abi)}</div>
      </div>
      <div class="card">
        <h3>အသံမှတ်သားမော်ဒယ်</h3>
        <select id="selAsr" class="btn" style="width:100%;padding:12px">
          ${models.filter((m) => m.kind === 'asr').map((m) => `<option value="${m.id}" ${cfg.asrModel === m.name ? 'selected' : ''}>${esc(m.label)}${m.installed ? '' : ' (မထည့်ရသေး)'}</option>`).join('')}
        </select>
        <div class="slabel" style="margin-top:10px"><span>ဘာသာစကား</span><span id="vLang">${esc(cfg.asrLang || 'my')}</span></div>
        <select id="selLang" class="btn" style="width:100%;padding:12px">
          <option value="my" ${(cfg.asrLang || 'my') === 'my' ? 'selected' : ''}>မြန်မာ (my)</option>
          <option value="en" ${cfg.asrLang === 'en' ? 'selected' : ''}>English (en)</option>
          <option value="auto" ${cfg.asrLang === 'auto' ? 'selected' : ''}>အလိုအလျောက် (auto)</option>
        </select>
      </div>
      <div class="card">
        <h3>မှတ်ဉာဏ်</h3>
        <button id="btnUnloadTts" class="btn" style="width:100%">TTS မော်ဒယ်ကို memory မှ ဖယ်မည်</button>
      </div>`;
    bindRange($('sThreads'));
    $('sThreads').addEventListener('input', () => {
      const v = Number($('sThreads').value);
      $('vThreads').textContent = v;
      B.saveConfig(JSON.stringify({ threads: v }));
      cfg.threads = v;
    });
    $('selAsr').addEventListener('change', () => {
      const m = models.find((x) => x.id === $('selAsr').value);
      if (m) { B.saveConfig(JSON.stringify({ asrModel: m.name })); cfg.asrModel = m.name; }
    });
    $('selLang').addEventListener('change', () => {
      const l = $('selLang').value;
      B.saveConfig(JSON.stringify({ asrLang: l }));
      cfg.asrLang = l;
      $('vLang').textContent = l;
    });
    $('btnUnloadTts').addEventListener('click', () => { B.unloadTts(); toast('TTS မော်ဒယ် ဖယ်လိုက်ပြီ'); });
  }

  // ------------------------------------------------------------------ sheets
  function openSheet(id) {
    $('sheetBg').classList.remove('hidden');
    $(id).classList.remove('hidden');
  }
  function closeSheets() {
    stopPreview();
    $('sheetBg').classList.add('hidden');
    document.querySelectorAll('.sheet').forEach((s) => s.classList.add('hidden'));
  }
  $('sheetBg').addEventListener('click', closeSheets);
  document.querySelectorAll('[data-close]').forEach((b) => b.addEventListener('click', closeSheets));
  $('btnModels').addEventListener('click', () => { refreshModels(); openSheet('sheetModels'); });
  $('btnSettings').addEventListener('click', () => { renderSettings(); openSheet('sheetSettings'); });
  $('voicePick').addEventListener('click', openVoicePicker);
  $('btnVoiceCancel').addEventListener('click', () => { pick = null; closeSheets(); });
  $('btnVoiceConfirm').addEventListener('click', confirmVoicePick);

  // ------------------------------------------------------------------ native events
  function onEvent(e) {
    if (!e || !e.type) return;
    if (e.type === 'download') return onDownload(e);
    if (e.type === 'tts') return onTts(e);
    if (e.type === 'asr') return onAsr(e);
    if (e.type === 'clone') return onClone(e);
  }

  function onDownload(e) {
    const el = $('model-' + e.id);
    if (e.state === 'progress') {
      if (el) {
        const bar = el.querySelector('.pbar');
        bar.classList.remove('hidden');
        const pct = e.total > 0 ? Math.min(100, Math.round(e.received * 100 / e.total)) : 0;
        bar.querySelector('i').style.width = pct + '%';
        el.querySelector('.md').textContent = `${e.extra || ''} ${pct}% (${fmtMB(e.received)} / ${fmtMB(e.total)})`;
      }
      return;
    }
    if (e.state === 'done') { toast('ဒေါင်းလုဒ် ပြီးပြီ'); refreshModels(); return; }
    if (e.state === 'deleted') { refreshModels(); return; }
    if (e.state === 'cancelled') { toast('ဒေါင်းလုဒ် ပယ်ဖျက်လိုက်ပြီ'); refreshModels(); return; }
    if (e.state === 'error') { toast('ဒေါင်းလုဒ် အမှား: ' + (e.extra || '')); refreshModels(); }
  }

  function onTts(e) {
    if (e.state === 'boot') { setStatus('အသံအင်ဂျင် အဆင်သင့်'); return; }
    if (e.state === 'exporting') {
      const m = String(e.msg || '');
      setTtsStatus(m === 'loading' ? 'မော်ဒယ် တင်နေသည်…'
        : ('အသံဖိုင် ပြင်ဆင်နေသည်…' + (m && m !== '0' ? ' (' + m + ')' : '')));
      return;
    }
    if (e.state === 'exported') {
      setExporting(false);
      const saved = 'သိမ်းပြီးပါပြီ — ' + (e.msg || '');
      setTtsStatus(saved);
      toast(saved);
      return;
    }
    if ((e.state === 'error' || e.state === 'idle') && exporting) setExporting(false);
    if (e.state === 'loading' && e.msg && String(e.msg).indexOf('vip') === 0) { setTtsStatus('VIP အသံ engine တင်နေသည်…'); return; }
    if (previewKey && ['done', 'error', 'unloaded'].indexOf(e.state) >= 0) {
      previewKey = null;
      updatePreviewUI();
    } else if (previewKey && e.state === 'idle' && Date.now() - previewStart > 900) {
      previewKey = null;
      updatePreviewUI();
    }
    const map = {
      speaking: 'ပြင်ဆင်နေသည်…', loading: 'မော်ဒယ် တင်နေသည်…', loaded: 'မော်ဒယ် တင်ပြီး',
      playing: 'ဖတ်ပြနေသည်…', done: 'ဖတ်ပြီးပါပြီ', idle: '', error: 'အမှား: ' + (e.msg || ''),
      unloaded: 'မော်ဒယ် ဖယ်လိုက်ပြီ', rendered: e.msg || 'rendered'
    };
    if (e.state === 'error') { setTtsStatus(map.error, true); toast(map.error); return; }
    if (e.state === 'idle') { setTtsStatus($('ttsStatus').classList.contains('err') ? $('ttsStatus').textContent : ''); return; }
    setTtsStatus(map[e.state] != null ? map[e.state] : (e.msg || e.state));
  }

  function onAsr(e) {
    if (e.state === 'recording') {
      sttRecording = true;
      $('btnMic').classList.add('rec');
      setSttState('နားထောင်နေသည်…');
      $('sttHint').textContent = 'လွှတ်လိုက်ရင် ရပ်ပြီး စာသားထုတ်မည်';
      renderBars($('sttBars'), e.level);
      return;
    }
    if (e.state === 'transcribing') {
      sttRecording = false;
      $('btnMic').classList.remove('rec');
      setSttState('စာသားထုတ်နေသည်…');
      $('sttHint').textContent = 'ခဏစောင့်ပါ…';
      return;
    }
    if (e.state === 'done') {
      sttRecording = false;
      $('btnMic').classList.remove('rec');
      lastSttText = e.text || '';
      $('sttText').textContent = lastSttText || '—';
      setSttState('ပြီးပါပြီ');
      $('sttHint').textContent = 'ထပ်ဖမ်းရန် မိုက်ကို ဖိထားပါ';
      return;
    }
    if (e.state === 'empty' || e.state === 'error') {
      sttRecording = false;
      $('btnMic').classList.remove('rec');
      setSttState(e.state === 'empty' ? 'အသံ မကြားပါ' : 'အမှား');
      $('sttHint').textContent = e.msg || (e.state === 'empty' ? 'မိုက်နဲ့ နီးနီး ပြောကြည့်ပါ' : 'ထပ်စမ်းကြည့်ပါ');
      if (e.state === 'error') toast(e.msg || 'အမှား');
      return;
    }
    if (e.state === 'idle') {
      sttRecording = false;
      $('btnMic').classList.remove('rec');
      setSttState('မိုက်ကို ဖိထားပြီး ပြောပါ');
      $('sttHint').textContent = 'ဖိထားစဉ် အသံသွင်းမည် — လွှတ်လိုက်ရင် ရပ်ပြီး စာသားထုတ်ပေးမည်';
    }
  }

  function onClone(e) {
    if (e.state === 'recording') {
      cloneRecording = true;
      $('btnCloneRec').classList.add('rec');
      renderBars($('cloneBars'), e.level);
      return;
    }
    if (e.state === 'recorded') {
      cloneRecording = false;
      $('btnCloneRec').classList.remove('rec');
      $('btnCloneStop').disabled = true;
      $('btnCloneCancel').disabled = true;
      lastRecorded = { seconds: e.seconds || 0 };
      $('cloneHint').textContent = `နမူနာအသံ ${e.seconds || '?'} စက္ကန့် ရပြီ — အောက်မှ အသံပုံစံ ဖန်တီးပါ`;
      $('cloneBuildCard').classList.remove('hidden');
      $('cloneName').value = $('cloneName').value || 'ငါ့အသံ';
      renderBaseVoices();
      $('cloneBuildCard').scrollIntoView({ behavior: 'smooth', block: 'nearest' });
      return;
    }
    if (e.state === 'analyzing') { $('cloneBuildStatus').textContent = 'အသံကို ခွဲခြမ်းစိတ်ဖြာနေသည်…'; return; }
    if (e.state === 'calibrating') { $('cloneBuildStatus').textContent = 'အခြေခံအသံနှင့် နှိုင်းယှဉ်နေသည်…'; return; }
    if (e.state === 'done' && e.profile) {
      const p = e.profile;
      B.saveClone(JSON.stringify(p));
      B.setActiveClone(p.id);
      $('cloneBuildStatus').textContent = '';
      $('cloneBuildCard').classList.add('hidden');
      $('cloneHint').textContent = 'အသံပုံစံ ဖန်တီးပြီးပါပြီ — အောက်က "စမ်းမည်" နှိပ်ပြီး နားထောင်ပါ';
      refreshClones();
      openTune(p);
      toast('အသံပုံစံ "' + p.name + '" ဖန်တီးပြီးပါပြီ');
      return;
    }
    if (e.state === 'empty' || e.state === 'error') {
      cloneRecording = false;
      $('btnCloneRec').classList.remove('rec');
      $('btnCloneStop').disabled = true;
      $('btnCloneCancel').disabled = true;
      const msg = e.msg || 'အမှား';
      $('cloneHint').textContent = msg;
      $('cloneBuildStatus').textContent = msg;
      $('cloneBuildStatus').classList.add('err');
      toast(msg);
      return;
    }
    if (e.state === 'idle') {
      cloneRecording = false;
      $('btnCloneRec').classList.remove('rec');
    }
  }

  function setStatus(t) { $('statusText').textContent = t; }
  function setSttState(t) { const el = $('sttState'); if (el) el.textContent = t; }

  window.Saya = { onEvent };
  if (B) boot();
})();
