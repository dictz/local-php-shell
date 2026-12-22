(function() {
  if (window.__androidShellPolyfillInstalled) return;
  window.__androidShellPolyfillInstalled = true;

  if (window.AndroidShellBridge && typeof window.AndroidShellBridge.printPage === 'function') {
    window.print = function() {
      window.AndroidShellBridge.printPage();
    };
  }

  var pendingBlobs = Object.create(null);
  var origRevoke = URL.revokeObjectURL;

  URL.revokeObjectURL = function(url) {
    var key = String(url || '');
    setTimeout(function() {
      delete pendingBlobs[key];
      try { origRevoke.call(URL, key); } catch (_) {}
    }, 60000);
  };

  window.__androidCancelBlob = function(blobUrl) {
    delete pendingBlobs[String(blobUrl || '')];
  };

  window.__androidDownloadBlob = function(blobUrl, suggestedName) {
    if (!window.AndroidShellBridge || !window.AndroidShellBridge.requestBlobDownload) return;
    var url = String(blobUrl || '');
    var name = String(suggestedName || 'download');

    fetch(url).then(function(resp) {
      return resp.blob();
    }).then(function(blob) {
      pendingBlobs[url] = blob;
      window.AndroidShellBridge.requestBlobDownload(url, name);
    }).catch(function() {
      window.AndroidShellBridge.requestBlobDownload(url, name);
    });
  };

  window.__androidStreamBlob = function(blobUrl, fileName) {
    var url = String(blobUrl || '');
    var blobPromise = pendingBlobs[url]
      ? Promise.resolve(pendingBlobs[url])
      : fetch(url).then(function(resp) { return resp.blob(); });

    blobPromise.then(function(blob) {
      delete pendingBlobs[url];
      if (!window.AndroidShellBridge || !window.AndroidShellBridge.beginChunkedDownload) return;

      var mime = blob.type || 'application/octet-stream';
      var transferId = window.AndroidShellBridge.beginChunkedDownload(fileName || 'download', mime);
      if (!transferId) return;

      var chunkSize = 256 * 1024; // 256 KB (~340 KB в Base64) для безопасной передачи через Binder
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
    }).catch(function() {
      delete pendingBlobs[url];
    });
  };

  function handleAnchorDownload(el, e) {
    if (!el) return false;
    var rawHref = (el.getAttribute('href') || el.href || '').trim();
    if (!rawHref) return false;

    var lowerHref = rawHref.toLowerCase();
    var fileName = el.getAttribute('download') || '';

    if (lowerHref.indexOf('blob:') === 0 || lowerHref.indexOf('data:') === 0) {
      if (e) e.preventDefault();
      window.__androidDownloadBlob(rawHref, fileName || 'download');
      return true;
    }

    if (el.hasAttribute('download')) {
      try {
        var parsed = new URL(rawHref, window.location.href);
        var isLocal = parsed.hostname === '127.0.0.1' ||
                      parsed.hostname === 'localhost' ||
                      parsed.origin === window.location.origin;

        if ((parsed.protocol === 'http:' || parsed.protocol === 'https:') && isLocal) {
          if (window.AndroidShellBridge && typeof window.AndroidShellBridge.downloadInternalUrl === 'function') {
            if (e) e.preventDefault();
            window.AndroidShellBridge.downloadInternalUrl(parsed.href, fileName);
            return true;
          }
        }
      } catch (_) {}
    }

    return false;
  }

  document.addEventListener('click', function(e) {
    var el = e.target && e.target.closest ? e.target.closest('a') : null;
    if (el) {
      handleAnchorDownload(el, e);
    }
  }, true);

  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function() {
    if (!document.contains(this)) {
      if (handleAnchorDownload(this, null)) {
        return;
      }
    }
    return origClick.apply(this, arguments);
  };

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

  function attachEventTarget(obj) {
    obj._listeners = Object.create(null);
    obj.addEventListener = function(type, fn) {
      if (typeof fn !== 'function') return;
      var key = String(type || '');
      if (!this._listeners[key]) this._listeners[key] = [];
      if (this._listeners[key].indexOf(fn) === -1) {
        this._listeners[key].push(fn);
      }
    };
    obj.removeEventListener = function(type, fn) {
      var key = String(type || '');
      var list = this._listeners[key];
      if (!list) return;
      var idx = list.indexOf(fn);
      if (idx >= 0) list.splice(idx, 1);
    };
    obj.dispatchEvent = function(ev) {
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
    attachEventTarget(this);
  }

  window.__androidTtsEvent = function(id, type, errCode, elapsedMs) {
    var u = utterances[id];
    if (!u) return;
    if (type === 'end' || type === 'error') {
      delete utterances[id];
    }
    var ev = makeUtteranceEvent(type, u, errCode, elapsedMs);
    u.dispatchEvent(ev);
  };

  function numOrDefault(val, def) {
    return (typeof val === 'number' && isFinite(val)) ? val : def;
  }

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
        if (!window.AndroidShellBridge || typeof window.AndroidShellBridge.ttsGetVoices !== 'function') {
          return [];
        }
        var raw = window.AndroidShellBridge.ttsGetVoices();
        return JSON.parse(raw || '[]');
      } catch (_) {
        return [];
      }
    },
    speak: function(u) {
      if (!u) return;
      this.paused = false;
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

      if (!window.AndroidShellBridge || typeof window.AndroidShellBridge.ttsSpeak !== 'function') {
        setTimeout(function() {
          window.__androidTtsEvent(id, 'error', 'synthesis-unavailable', 0);
        }, 0);
        return;
      }

      var vId = (u.voice && (u.voice.voiceURI || u.voice.name))
        ? String(u.voice.voiceURI || u.voice.name)
        : '';

      window.AndroidShellBridge.ttsSpeak(
        id,
        text,
        String(u.lang || ''),
        vId,
        numOrDefault(u.rate, 1),
        numOrDefault(u.pitch, 1),
        numOrDefault(u.volume, 1)
      );
    },
    cancel: function() {
      this.paused = false;
      var pendingIds = Object.keys(utterances);
      for (var i = 0; i < pendingIds.length; i++) {
        window.__androidTtsEvent(pendingIds[i], 'error', 'interrupted', 0);
      }
      if (window.AndroidShellBridge && typeof window.AndroidShellBridge.ttsCancel === 'function') {
        window.AndroidShellBridge.ttsCancel();
      }
    },
    pause: function() {
      this.paused = true;
      if (window.AndroidShellBridge && typeof window.AndroidShellBridge.ttsPause === 'function') {
        window.AndroidShellBridge.ttsPause();
      }
    },
    resume: function() {
      this.paused = false;
      if (window.AndroidShellBridge && typeof window.AndroidShellBridge.ttsResume === 'function') {
        window.AndroidShellBridge.ttsResume();
      }
    }
  };
  attachEventTarget(synth);

  window.__androidTtsVoicesChanged = function() {
    synth.dispatchEvent({ type: 'voiceschanged', target: synth });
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
