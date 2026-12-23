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

  var MIME_TO_EXT = {
    'text/plain': 'txt',
    'text/html': 'html',
    'text/css': 'css',
    'text/csv': 'csv',
    'text/javascript': 'js',
    'application/javascript': 'js',
    'application/json': 'json',
    'application/pdf': 'pdf',
    'application/zip': 'zip',
    'application/gzip': 'gz',
    'application/xml': 'xml',
    'image/png': 'png',
    'image/jpeg': 'jpg',
    'image/webp': 'webp',
    'image/gif': 'gif',
    'image/svg+xml': 'svg',
    'audio/mpeg': 'mp3',
    'audio/wav': 'wav',
    'audio/ogg': 'ogg',
    'video/mp4': 'mp4',
    'video/webm': 'webm'
  };

  function ensureExtension(fileName, mimeType) {
    var name = String(fileName || 'download').trim() || 'download';
    if (name.indexOf('.') > 0 && name.lastIndexOf('.') < name.length - 1) {
      return name;
    }
    var cleanMime = String(mimeType || '').split(';')[0].trim().toLowerCase();
    var ext = MIME_TO_EXT[cleanMime];
    if (!ext && cleanMime.indexOf('/') > 0) {
      var sub = cleanMime.split('/')[1];
      if (sub && /^[a-z0-9]{1,6}$/.test(sub)) {
        ext = sub;
      }
    }
    return ext ? (name + '.' + ext) : name;
  }

  function storePendingBlob(url, blob) {
    pendingBlobs[url] = blob;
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

    if (isBase64) {
      var raw = atob(payload);
      var bytes = new Uint8Array(raw.length);
      for (var i = 0; i < raw.length; i++) {
        bytes[i] = raw.charCodeAt(i);
      }
      return new Blob([bytes], { type: mime });
    }

    var decoded = decodeURIComponent(payload);
    if (typeof TextEncoder === 'function') {
      return new Blob([new TextEncoder().encode(decoded)], { type: mime });
    }
    var utf8 = unescape(encodeURIComponent(decoded));
    var fallbackBytes = new Uint8Array(utf8.length);
    for (var j = 0; j < utf8.length; j++) {
      fallbackBytes[j] = utf8.charCodeAt(j);
    }
    return new Blob([fallbackBytes], { type: mime });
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
      if (!resp.ok) throw new Error('Failed to fetch blob');
      return resp.blob();
    });
  }

  URL.revokeObjectURL = function(url) {
    var key = String(url || '');
    setTimeout(function() {
      delete pendingBlobs[key];
      try { origRevoke.call(URL, key); } catch (_) {}
    }, 15000);
  };

  window.__androidCancelBlob = function(blobUrl) {
    delete pendingBlobs[String(blobUrl || '')];
  };

  window.__androidCancelBlobs = function(blobUrls) {
    if (!Array.isArray(blobUrls)) return;
    for (var i = 0; i < blobUrls.length; i++) {
      delete pendingBlobs[String(blobUrls[i] || '')];
    }
  };

  window.__androidDownloadBlob = function(blobUrl, suggestedName) {
    if (!bridge || !bridge.requestBlobDownload) return;
    var url = String(blobUrl || '');
    var rawName = String(suggestedName || 'download');

    resolveUrlToBlob(url).then(function(blob) {
      storePendingBlob(url, blob);
      var finalName = ensureExtension(rawName, blob.type);
      bridge.requestBlobDownload(url, finalName);
    }).catch(function() {
      delete pendingBlobs[url];
    });
  };

  window.__androidStreamBlob = function(blobUrl, fileName, batchId) {
    var url = String(blobUrl || '');
    var bId = String(batchId || '');

    function notifyError() {
      delete pendingBlobs[url];
      if (bridge && typeof bridge.onBlobStreamFailed === 'function') {
        bridge.onBlobStreamFailed(bId);
      }
    }

    resolveUrlToBlob(url).then(function(blob) {
      delete pendingBlobs[url];
      if (!bridge || !bridge.beginChunkedDownload) return;

      var mime = blob.type || 'application/octet-stream';
      var finalName = ensureExtension(fileName || 'download', mime);
      var transferId = (typeof bridge.beginChunkedDownloadBatch === 'function')
        ? bridge.beginChunkedDownloadBatch(finalName, mime, bId)
        : bridge.beginChunkedDownload(finalName, mime);

      if (!transferId) {
        notifyError();
        return;
      }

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
      notifyError();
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
    if (handleAnchorDownload(this, null)) {
      return;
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
      if (Object.keys(utterances).length === 0) {
        synth.paused = false;
      }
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

  // --- 4. Clipboard API (асинхронное чтение и потоковая запись) ---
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

    var MAX_CLIPBOARD_IMAGE_BYTES = 16 * 1024 * 1024; // 16 МБ
    var CLIPBOARD_CHUNK_SIZE = 256 * 1024; // 256 КБ
    var clipboardCallbacks = Object.create(null);
    var clipboardReqCounter = 0;

    function createClipboardRequest(onResolve, onReject) {
      var reqId = 'clip_' + (++clipboardReqCounter);
      var timer = setTimeout(function() {
        if (clipboardCallbacks[reqId]) {
          delete clipboardCallbacks[reqId];
          onReject(new DOMException('Clipboard read timeout', 'NotAllowedError'));
        }
      }, 5000);

      clipboardCallbacks[reqId] = function(ok, payload) {
        clearTimeout(timer);
        delete clipboardCallbacks[reqId];
        if (ok) {
          onResolve(payload);
        } else {
          onReject(new DOMException(String(payload || 'Clipboard read denied'), 'NotAllowedError'));
        }
      };
      return reqId;
    }

    window.__androidClipboardCallback = function(reqId, ok, payload) {
      var cb = clipboardCallbacks[String(reqId || '')];
      if (typeof cb === 'function') {
        cb(!!ok, payload);
      }
    };

    function base64ToUint8Array(b64) {
      var bin = atob(b64);
      var arr = new Uint8Array(bin.length);
      for (var i = 0; i < bin.length; i++) {
        arr[i] = bin.charCodeAt(i);
      }
      return arr;
    }

    function blobToUtf8Text(blob) {
      if (typeof blob === 'string') return Promise.resolve(blob);
      if (blob && typeof blob.text === 'function') {
        return blob.text();
      }
      return new Promise(function(resolve, reject) {
        var reader = new FileReader();
        reader.onload = function() {
          resolve(String(reader.result || ''));
        };
        reader.onerror = function() {
          reject(new Error('Failed to read text blob'));
        };
        reader.readAsText(blob, 'UTF-8');
      });
    }

    function streamImageBlobToClipboard(blob, mimeType) {
      return new Promise(function(resolve, reject) {
        if (!blob || typeof blob.size !== 'number') {
          reject(new DOMException('Invalid image blob', 'DataError'));
          return;
        }
        if (blob.size <= 0 || blob.size > MAX_CLIPBOARD_IMAGE_BYTES) {
          reject(new DOMException('Image size exceeds 16 MB limit', 'DataError'));
          return;
        }
        if (typeof bridge.beginClipboardImageWrite !== 'function') {
          reject(new DOMException('Chunked clipboard write unsupported', 'NotAllowedError'));
          return;
        }

        var transferId = bridge.beginClipboardImageWrite(mimeType, blob.size);
        if (!transferId) {
          reject(new DOMException('Failed to initialize clipboard image write', 'NotAllowedError'));
          return;
        }

        var offset = 0;
        function sendNextChunk() {
          if (offset >= blob.size) {
            var ok = bridge.finishClipboardImageWrite(transferId);
            if (ok) resolve();
            else reject(new DOMException('Failed to finalize clipboard image', 'NotAllowedError'));
            return;
          }
          var slice = blob.slice(offset, offset + CLIPBOARD_CHUNK_SIZE);
          offset += CLIPBOARD_CHUNK_SIZE;
          var reader = new FileReader();
          reader.onload = function() {
            var dataUrl = String(reader.result || '');
            var comma = dataUrl.indexOf(',');
            var b64 = comma >= 0 ? dataUrl.slice(comma + 1) : '';
            if (bridge.appendClipboardImageChunk(transferId, b64)) {
              sendNextChunk();
            } else {
              bridge.abortClipboardImageWrite(transferId);
              reject(new DOMException('Failed to write clipboard chunk', 'NotAllowedError'));
            }
          };
          reader.onerror = function() {
            bridge.abortClipboardImageWrite(transferId);
            reject(new DOMException('Failed to read image slice', 'NotAllowedError'));
          };
          reader.readAsDataURL(slice);
        }

        sendNextChunk();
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
          if (typeof bridge.clipboardReadTextAsync === 'function') {
            var reqId = createClipboardRequest(function(res) {
              resolve(String(res == null ? '' : res));
            }, reject);
            bridge.clipboardReadTextAsync(reqId);
            return;
          }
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
        var imageType = null;
        var textType = null;

        for (var i = 0; i < types.length; i++) {
          var t = String(types[i] || '');
          if (!imageType && t.indexOf('image/') === 0) {
            imageType = t;
          }
          if (!textType && (t === 'text/plain' || t === 'text/html')) {
            textType = t;
          }
        }

        if (imageType) {
          return first.getType(imageType).then(function(blob) {
            return streamImageBlobToClipboard(blob, imageType);
          });
        }

        if (textType) {
          return first.getType(textType).then(function(data) {
            return blobToUtf8Text(data);
          }).then(function(str) {
            return customClipboard.writeText(str);
          });
        }

        return Promise.reject(new DOMException('Unsupported ClipboardItem type', 'DataError'));
      },
      read: function() {
        return new Promise(function(resolve, reject) {
          if (typeof bridge.beginClipboardReadAsync !== 'function') {
            reject(new DOMException('Clipboard read unsupported', 'NotAllowedError'));
            return;
          }

          var reqId = createClipboardRequest(function(metaRaw) {
            try {
              var meta = JSON.parse(metaRaw || '{}');
              var map = {};
              var hasAny = false;

              if (typeof meta.text === 'string' && meta.text.length > 0) {
                map['text/plain'] = new Blob([meta.text], { type: 'text/plain' });
                hasAny = true;
              }

              if (meta.imageReadId && meta.imageType) {
                var readId = meta.imageReadId;
                var parts = [];
                var totalBytes = 0;
                try {
                  while (true) {
                    var b64Chunk = bridge.readClipboardImageChunk(readId, CLIPBOARD_CHUNK_SIZE);
                    if (!b64Chunk) break;
                    var bytes = base64ToUint8Array(b64Chunk);
                    totalBytes += bytes.length;
                    if (totalBytes > MAX_CLIPBOARD_IMAGE_BYTES) {
                      throw new Error('Clipboard image exceeds size limit');
                    }
                    parts.push(bytes);
                  }
                } finally {
                  if (typeof bridge.finishClipboardRead === 'function') {
                    bridge.finishClipboardRead(readId);
                  }
                }
                if (parts.length > 0) {
                  map[meta.imageType] = new Blob(parts, { type: meta.imageType });
                  hasAny = true;
                }
              }

              if (!hasAny) {
                resolve([]);
              } else {
                resolve([new window.ClipboardItem(map)]);
              }
            } catch (e) {
              reject(new DOMException('Clipboard read error', 'NotAllowedError'));
            }
          }, reject);

          bridge.beginClipboardReadAsync(reqId);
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
