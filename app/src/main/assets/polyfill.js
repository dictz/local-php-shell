(function() {
  if (window.__androidShellPolyfillInstalled) return;
  window.__androidShellPolyfillInstalled = true;

  var bridge = window.AndroidShellBridge;

  // --- 1. Печать ---
  if (bridge && typeof bridge.printPage === 'function') {
    window.print = function() {
      bridge.printPage();
    };
  }

  // --- 2. Скачивание Blob / Data URL и защита от раннего revokeObjectURL ---
  var pendingBlobs = Object.create(null);
  var origRevoke = URL.revokeObjectURL;

  function storePendingBlob(url, blob) {
    pendingBlobs[url] = blob;
    // Страховочный таймаут (5 минут), если скачивание зависло без вызова cancel/stream
    setTimeout(function() {
      if (pendingBlobs[url] === blob) {
        delete pendingBlobs[url];
      }
    }, 300000);
  }

  function dataUrlToBlob(dataUrl) {
    var comma = dataUrl.indexOf(',');
    if (comma < 0) throw new Error('Invalid data URL');
    var meta = dataUrl.slice(5, comma);
    var payload = dataUrl.slice(comma + 1);
    var mime = meta.split(';')[0] || 'application/octet-stream';
    var isBase64 = /;base64/i.test(meta);
    var raw = isBase64 ? atob(payload) : decodeURIComponent(payload);
    var bytes = new Uint8Array(raw.length);
    for (var i = 0; i < raw.length; i++) {
      bytes[i] = raw.charCodeAt(i);
    }
    return new Blob([bytes], { type: mime });
  }

  function resolveUrlToBlob(url) {
    if (pendingBlobs[url]) {
      return Promise.resolve(pendingBlobs[url]);
    }
    if (url.toLowerCase().indexOf('data:') === 0) {
      return new Promise(function(resolve, reject) {
        try {
          resolve(dataUrlToBlob(url));
        } catch (err) {
          reject(err);
        }
      });
    }
    return fetch(url).then(function(resp) {
      return resp.blob();
    });
  }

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
    if (!bridge || !bridge.requestBlobDownload) return;
    var url = String(blobUrl || '');
    var name = String(suggestedName || 'download');

    resolveUrlToBlob(url).then(function(blob) {
      storePendingBlob(url, blob);
      bridge.requestBlobDownload(url, name);
    }).catch(function() {
      bridge.requestBlobDownload(url, name);
    });
  };

  window.__androidStreamBlob = function(blobUrl, fileName) {
    var url = String(blobUrl || '');
    resolveUrlToBlob(url).then(function(blob) {
      delete pendingBlobs[url];
      if (!bridge || !bridge.beginChunkedDownload) return;

      var mime = blob.type || 'application/octet-stream';
      var transferId = bridge.beginChunkedDownload(fileName || 'download', mime);
      if (!transferId) return;

      var chunkSize = 256 * 1024;
      var offset = 0;

      function readNext() {
        if (offset >= blob.size) {
          bridge.finishChunkedDownload(transferId);
          return;
        }
        var slice = blob.slice(offset, offset + chunkSize);
        offset += chunkSize;
        var reader = new FileReader();
        reader.onload = function() {
          var dataUrl = String(reader.result || '');
          var comma = dataUrl.indexOf(',');
          var b64 = comma >= 0 ? dataUrl.slice(comma + 1) : '';
          if (bridge.appendChunk(transferId, b64)) {
            readNext();
          } else {
            bridge.abortChunkedDownload(transferId);
          }
        };
        reader.onerror = function() {
          bridge.abortChunkedDownload(transferId);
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
          if (bridge && typeof bridge.downloadInternalUrl === 'function') {
            if (e) e.preventDefault();
            bridge.downloadInternalUrl(parsed.href, fileName);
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

  // --- 3. Web Speech API (TTS) ---
  var utterances = Object.create(null);
  var idCounter = 0;
  var cachedVoices = null;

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
      if (cachedVoices !== null) return cachedVoices;
      try {
        if (!bridge || typeof bridge.ttsGetVoices !== 'function') {
          return [];
        }
        var raw = bridge.ttsGetVoices();
        var parsed = JSON.parse(raw || '[]');
        if (parsed.length > 0) {
          cachedVoices = parsed;
        }
        return parsed;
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

      if (!bridge || typeof bridge.ttsSpeak !== 'function') {
        setTimeout(function() {
          window.__androidTtsEvent(id, 'error', 'synthesis-unavailable', 0);
        }, 0);
        return;
      }

      var vId = (u.voice && (u.voice.voiceURI || u.voice.name))
        ? String(u.voice.voiceURI || u.voice.name)
        : '';

      bridge.ttsSpeak(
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
      if (bridge && typeof bridge.ttsCancel === 'function') {
        bridge.ttsCancel();
      }
    },
    pause: function() {
      if (!this.speaking || this.paused) return;
      this.paused = true;
      if (bridge && typeof bridge.ttsPause === 'function') {
        bridge.ttsPause();
      }
    },
    resume: function() {
      if (!this.paused) return;
      this.paused = false;
      if (bridge && typeof bridge.ttsResume === 'function') {
        bridge.ttsResume();
      }
    }
  };
  attachEventTarget(synth);

  window.__androidTtsVoicesChanged = function() {
    cachedVoices = null;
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

  // --- 4. Clipboard API (текст + изображения) ---
  if (bridge && typeof bridge.clipboardWriteText === 'function') {
    if (typeof window.ClipboardItem !== 'function') {
      window.ClipboardItem = function(items) {
        this._items = items || {};
        this.types = Object.keys(this._items);
      };
      window.ClipboardItem.prototype.getType = function(type) {
        var val = this._items[type];
        if (!val) return Promise.reject(new DOMException('Type not found', 'NotFoundError'));
        return Promise.resolve(val);
      };
    }

    function blobToBase64(blob) {
      return new Promise(function(resolve, reject) {
        var reader = new FileReader();
        reader.onload = function() {
          var res = String(reader.result || '');
          var comma = res.indexOf(',');
          resolve(comma >= 0 ? res.slice(comma + 1) : '');
        };
        reader.onerror = function() {
          reject(new Error('Failed to read blob'));
        };
        reader.readAsDataURL(blob);
      });
    }

    var customClipboard = {
      writeText: function(text) {
        return new Promise(function(resolve, reject) {
          var ok = bridge.clipboardWriteText(String(text == null ? '' : text));
          if (ok) resolve();
          else reject(new DOMException('Clipboard write failed', 'NotAllowedError'));
        });
      },
      readText: function() {
        return new Promise(function(resolve, reject) {
          if (typeof bridge.clipboardReadText !== 'function') {
            reject(new DOMException('Clipboard read unsupported', 'NotAllowedError'));
            return;
          }
          var res = bridge.clipboardReadText();
          if (res === null || res === undefined) {
            reject(new DOMException('Clipboard read denied', 'NotAllowedError'));
          } else {
            resolve(String(res));
          }
        });
      },
      write: function(clipboardItems) {
        if (!Array.isArray(clipboardItems) || clipboardItems.length === 0) {
          return Promise.resolve();
        }
        var first = clipboardItems[0];
        var types = first.types || [];
        var imageType = types.find(function(t) { return t.indexOf('image/') === 0; });
        if (imageType && typeof bridge.clipboardWriteImageBase64 === 'function') {
          return first.getType(imageType).then(function(blob) {
            return blobToBase64(blob);
          }).then(function(b64) {
            var ok = bridge.clipboardWriteImageBase64(b64, imageType);
            if (!ok) throw new DOMException('Image clipboard write failed', 'NotAllowedError');
          });
        }
        var textType = types.find(function(t) { return t === 'text/plain' || t === 'text/html'; });
        if (textType) {
          return first.getType(textType).then(function(data) {
            if (typeof data === 'string') return data;
            return data.text ? data.text() : blobToBase64(data).then(atob);
          }).then(function(str) {
            return customClipboard.writeText(str);
          });
        }
        return Promise.reject(new DOMException('Unsupported ClipboardItem type', 'DataError'));
      },
      read: function() {
        return new Promise(function(resolve, reject) {
          if (typeof bridge.clipboardReadItemsJson !== 'function') {
            reject(new DOMException('Clipboard read unsupported', 'NotAllowedError'));
            return;
          }
          try {
            var raw = bridge.clipboardReadItemsJson();
            var parsed = JSON.parse(raw || '[]');
            if (!parsed.length) {
              resolve([]);
              return;
            }
            var map = {};
            for (var i = 0; i < parsed.length; i++) {
              var entry = parsed[i];
              if (entry.base64) {
                var bin = atob(entry.base64);
                var arr = new Uint8Array(bin.length);
                for (var j = 0; j < bin.length; j++) arr[j] = bin.charCodeAt(j);
                map[entry.type] = new Blob([arr], { type: entry.type });
              } else if (entry.text !== undefined) {
                map[entry.type] = new Blob([entry.text], { type: entry.type });
              }
            }
            resolve([new window.ClipboardItem(map)]);
          } catch (e) {
            reject(new DOMException('Clipboard read error', 'NotAllowedError'));
          }
        });
      }
    };

    try {
      Object.defineProperty(navigator, 'clipboard', {
        configurable: true,
        get: function() { return customClipboard; }
      });
    } catch (_) {
      navigator.clipboard = customClipboard;
    }
  }
})();
