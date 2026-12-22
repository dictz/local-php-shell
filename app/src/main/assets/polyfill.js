(function() {
  if (window.__androidShellPolyfillInstalled) return;
  window.__androidShellPolyfillInstalled = true;

  if (window.AndroidShellBridge && typeof window.AndroidShellBridge.printPage === 'function') {
    window.print = function() {
      window.AndroidShellBridge.printPage();
    };
  }

  window.__androidDownloadBlob = function(blobUrl, suggestedName) {
    if (!window.AndroidShellBridge || !window.AndroidShellBridge.requestBlobDownload) return;
    window.AndroidShellBridge.requestBlobDownload(String(blobUrl || ''), String(suggestedName || 'download'));
  };

  window.__androidStreamBlob = function(blobUrl, fileName) {
    fetch(blobUrl).then(function(resp) {
      return resp.blob();
    }).then(function(blob) {
      var mime = blob.type || 'application/octet-stream';
      var transferId = window.AndroidShellBridge.beginChunkedDownload(fileName || 'download', mime);
      if (!transferId) return;
      var chunkSize = 1024 * 1024;
      var offset = 0;

      function readNext() {
        if (offset >= blob.size) {
          window.AndroidShellBridge.finishChunkedDownload(transferId);
          return;
        }
        var slice = blob.slice(offset, offset + chunkSize);
        offset += chunkSize;
        var reader = new FileReader();
        reader.onload = function() {
          var dataUrl = String(reader.result || '');
          var comma = dataUrl.indexOf(',');
          var b64 = comma >= 0 ? dataUrl.slice(comma + 1) : '';
          if (window.AndroidShellBridge.appendChunk(transferId, b64)) {
            readNext();
          } else {
            window.AndroidShellBridge.abortChunkedDownload(transferId);
          }
        };
        reader.onerror = function() {
          window.AndroidShellBridge.abortChunkedDownload(transferId);
        };
        reader.readAsDataURL(slice);
      }

      readNext();
    }).catch(function() {});
  };

  document.addEventListener('click', function(e) {
    var el = e.target;
    while (el && el.tagName !== 'A') el = el.parentElement;
    if (!el) return;
    var href = el.getAttribute('href') || el.href || '';
    if (!href) return;
    if (href.indexOf('blob:') === 0) {
      e.preventDefault();
      var bName = el.getAttribute('download') || 'download';
      window.__androidDownloadBlob(href, bName);
      return;
    }
    if (href.indexOf('data:') === 0) {
      e.preventDefault();
      var dName = el.getAttribute('download') || '';
      if (window.AndroidShellBridge && window.AndroidShellBridge.downloadInternalUrl) {
        window.AndroidShellBridge.downloadInternalUrl(href, dName);
      }
      return;
    }
    if (el.hasAttribute('download')) {
      try {
        var parsed = new URL(href, window.location.href);
        if ((parsed.protocol === 'http:' || parsed.protocol === 'https:') &&
            (parsed.hostname === '127.0.0.1' || parsed.hostname === 'localhost')) {
          e.preventDefault();
          window.AndroidShellBridge.downloadInternalUrl(parsed.href, el.getAttribute('download') || '');
        }
      } catch (_) {}
    }
  }, true);

  var utterances = Object.create(null);
  var idCounter = 0;

  function makeUtteranceEvent(type, u, errCode, elapsedMs) {
    return {
      type: type,
      utterance: u,
      target: u,
      currentTarget: u,
      srcElement: u,
      charIndex: 0,
      charLength: (u && typeof u.text === 'string') ? u.text.length : 0,
      elapsedTime: (typeof elapsedMs === 'number' && elapsedMs > 0) ? (elapsedMs / 1000) : 0,
      name: '',
      error: errCode || undefined,
      bubbles: false,
      cancelable: false,
      timeStamp: Date.now()
    };
  }

  function Utterance(text) {
    this.text = (text === undefined || text === null) ? '' : String(text);
    this.lang = '';
    this.voice = null;
    this.volume = 1;
    this.rate = 1;
    this.pitch = 1;
    this.onstart = null;
    this.onend = null;
    this.onerror = null;
    this.onpause = null;
    this.onresume = null;
    this.onmark = null;
    this.onboundary = null;
    this._listeners = Object.create(null);
  }

  Utterance.prototype.addEventListener = function(type, fn) {
    if (typeof fn !== 'function') return;
    var key = String(type || '');
    if (!this._listeners[key]) this._listeners[key] = [];
    if (this._listeners[key].indexOf(fn) === -1) {
      this._listeners[key].push(fn);
    }
  };

  Utterance.prototype.removeEventListener = function(type, fn) {
    var key = String(type || '');
    var list = this._listeners[key];
    if (!list) return;
    var idx = list.indexOf(fn);
    if (idx >= 0) list.splice(idx, 1);
  };

  Utterance.prototype.dispatchEvent = function(ev) {
    if (!ev || !ev.type) return true;
    var direct = this['on' + ev.type];
    if (typeof direct === 'function') {
      try { direct.call(this, ev); } catch (_) {}
    }
    var list = this._listeners[ev.type];
    if (list && list.length) {
      var copy = list.slice();
      for (var i = 0; i < copy.length; i++) {
        try { copy[i].call(this, ev); } catch (_) {}
      }
    }
    return true;
  };

  window.__androidTtsEvent = function(id, type, errCode, elapsedMs) {
    var u = utterances[id];
    if (!u) return;
    if (type === 'end' || type === 'error') {
      delete utterances[id];
    }
    var ev = makeUtteranceEvent(type, u, errCode, elapsedMs);
    u.dispatchEvent(ev);
  };

  var synth = {
    onvoiceschanged: null,
    get speaking() {
      return Object.keys(utterances).length > 0;
    },
    get pending() {
      return Object.keys(utterances).length > 1;
    },
    paused: false,
    getVoices: function() {
      try {
        var raw = window.AndroidShellBridge.ttsGetVoices();
        return JSON.parse(raw || '[]');
      } catch (_) {
        return [];
      }
    },
    speak: function(u) {
      if (!u) return;
      var id = 'utt_' + (++idCounter);
      utterances[id] = u;
      var text = (u.text === undefined || u.text === null) ? '' : String(u.text);
      if (text.length === 0) {
        setTimeout(function() {
          window.__androidTtsEvent(id, 'start', null, 0);
          window.__androidTtsEvent(id, 'end', null, 0);
        }, 0);
        return;
      }
      var vName = (u.voice && (u.voice.name || u.voice.voiceURI)) ? String(u.voice.name || u.voice.voiceURI) : '';
      window.AndroidShellBridge.ttsSpeak(
        id,
        text,
        String(u.lang || ''),
        vName,
        Number(u.rate || 1),
        Number(u.pitch || 1),
        Number(u.volume === undefined ? 1 : u.volume)
      );
    },
    cancel: function() {
      var pendingIds = Object.keys(utterances);
      for (var i = 0; i < pendingIds.length; i++) {
        window.__androidTtsEvent(pendingIds[i], 'error', 'interrupted', 0);
      }
      if (window.AndroidShellBridge && window.AndroidShellBridge.ttsCancel) {
        window.AndroidShellBridge.ttsCancel();
      }
    },
    pause: function() {
      this.paused = true;
    },
    resume: function() {
      this.paused = false;
    }
  };

  window.__androidTtsVoicesChanged = function() {
    if (typeof synth.onvoiceschanged === 'function') {
      try { synth.onvoiceschanged({ type: 'voiceschanged', target: synth }); } catch (_) {}
    }
  };

  window.SpeechSynthesisUtterance = Utterance;
  try {
    Object.defineProperty(window, 'speechSynthesis', {
      configurable: true,
      get: function() { return synth; }
    });
  } catch (_) {
    window.speechSynthesis = synth;
  }
})();
