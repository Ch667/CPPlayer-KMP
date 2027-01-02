/**
 * CPPlayer 便携接入 SDK（零依赖 ES Module）
 * 适用于浏览器 / Electron / Tauri / Node.js 18+ / WebView 游戏。
 */
export const DEFAULT_GAME_SCOPES = ['catalog', 'library', 'playback', 'control', 'stream'];

export class CPPlayerError extends Error {
  constructor(status, code, message) {
    super(message || `${code} (${status})`);
    this.name = 'CPPlayerError';
    this.status = status;
    this.code = code;
  }
}

export class CPPlayerClient {
  /**
   * @param {object} [options]
   * @param {string} [options.baseUrl='http://127.0.0.1:8080']
   * @param {string} [options.token='']
   * @param {string} [options.clientId]
   * @param {typeof fetch} [options.fetchImpl]
   */
  constructor({ baseUrl = 'http://127.0.0.1:8080', token = '', clientId, fetchImpl } = {}) {
    this.baseUrl = baseUrl.replace(/\/+$/, '');
    this.token = token;
    this.clientId = clientId || undefined;
    this.fetch = fetchImpl || globalThis.fetch.bind(globalThis);
  }

  // ---- 配对与授权（类似蓝牙配对） ----

  /** 查询服务信息与配对开关状态（无需令牌）。 */
  pairInfo() {
    return this._req('/api/v1/pair/info', { auth: false });
  }

  /**
   * 发起蓝牙式弹窗配对并自动轮询直到用户允许/拒绝/过期。
   * 成功后自动保存 `this.token` 并返回授权详情。
   */
  async pair({
    clientName,
    clientType = 'game',
    scopes = DEFAULT_GAME_SCOPES,
    persistent = true,
    pollIntervalMs = 1000,
    onCode,
    signal,
  }) {
    const req = await this._req('/api/v1/pair/request', {
      method: 'POST',
      auth: false,
      body: { clientId: this.clientId, clientName, clientType, scopes, persistent },
      signal,
    });
    if (onCode) onCode(req.pairCode, req);

    while (true) {
      await delay(pollIntervalMs, signal);
      const res = await this._req(
        `/api/v1/pair/status/${encodeURIComponent(req.requestId)}?pollToken=${encodeURIComponent(req.pollToken)}`,
        { auth: false, signal },
      );
      if (res.status === 'pending') continue;
      if (res.status === 'approved') {
        this.token = res.token || this.token;
        this.clientId = res.clientId || this.clientId;
        if (res.baseUrl) this.baseUrl = res.baseUrl.replace(/\/+$/, '');
        return res;
      }
      throw new CPPlayerError(403, res.status, res.message || `配对未通过：${res.status}`);
    }
  }

  /** 通过设置页展示的 6 位一次性配对码一步完成配对。 */
  async pairByCode(pairCode, { clientName, clientType = 'game', scopes = DEFAULT_GAME_SCOPES, persistent = true }) {
    const res = await this._req('/api/v1/pair/by-code', {
      method: 'POST',
      auth: false,
      body: { pairCode, clientId: this.clientId, clientName, clientType, scopes, persistent },
    });
    this.token = res.token || this.token;
    this.clientId = res.clientId || this.clientId;
    if (res.baseUrl) this.baseUrl = res.baseUrl.replace(/\/+$/, '');
    return res;
  }

  /** 主动撤销当前设备令牌。 */
  async revoke() {
    const res = await this._req('/api/v1/pair/revoke', { method: 'POST' });
    this.token = '';
    return res;
  }

  // ---- 内容与曲库 ----

  meta() {
    return this._req('/api/v1/meta');
  }

  search(keywords, { type = 1, limit = 20 } = {}) {
    return this._req('/api/v1/search', { method: 'POST', body: { keywords, type, limit } });
  }

  track(mediaId) {
    return this._req(`/api/v1/tracks/${encodeURIComponent(mediaId)}`);
  }

  myPlaylists({ limit = 50, offset = 0 } = {}) {
    return this._req(`/api/v1/me/playlists?limit=${limit}&offset=${offset}`);
  }

  playlistTracks(mediaId, { limit = 100, offset = 0 } = {}) {
    return this._req(`/api/v1/playlists/${encodeURIComponent(mediaId)}/tracks?limit=${limit}&offset=${offset}`);
  }

  album(mediaId) {
    return this._req(`/api/v1/albums/${encodeURIComponent(mediaId)}`);
  }

  recent(limit = 50) {
    return this._req(`/api/v1/library/recent?limit=${limit}`);
  }

  daily(limit = 30) {
    return this._req(`/api/v1/library/daily?limit=${limit}`);
  }

  lyrics(mediaId) {
    return this._req(`/api/v1/lyrics/${encodeURIComponent(mediaId)}`);
  }

  // ---- 播放状态与控制 ----

  playback() {
    return this._req('/api/v1/playback');
  }

  currentLyrics() {
    return this._req('/api/v1/playback/lyrics');
  }

  queue() {
    return this._req('/api/v1/playback/queue');
  }

  play() { return this._req('/api/v1/playback/play', { method: 'POST' }); }
  pause() { return this._req('/api/v1/playback/pause', { method: 'POST' }); }
  next() { return this._req('/api/v1/playback/next', { method: 'POST' }); }
  previous() { return this._req('/api/v1/playback/previous', { method: 'POST' }); }
  seek(positionMs) { return this._req('/api/v1/playback/seek', { method: 'POST', body: { positionMs } }); }
  volume(volume) { return this._req('/api/v1/playback/volume', { method: 'POST', body: { volume } }); }
  mode({ repeatMode, shuffle }) { return this._req('/api/v1/playback/mode', { method: 'POST', body: { repeatMode, shuffle } }); }
  playAt(index) { return this._req('/api/v1/playback/index', { method: 'POST', body: { index } }); }
  playQueue(mediaIds, { startIndex = 0, mode = 'replace' } = {}) {
    return this._req('/api/v1/playback/queue', { method: 'POST', body: { mediaIds, startIndex, mode } });
  }

  /** 订阅播放状态实时事件（SSE），返回取消订阅函数。 */
  onPlayback(callback) {
    const url = `${this.baseUrl}/api/v1/events${this.token ? `?token=${encodeURIComponent(this.token)}` : ''}`;
    const es = new EventSource(url);
    es.addEventListener('playback', (e) => {
      try { callback(JSON.parse(e.data)); } catch { /* ignore malformed event */ }
    });
    return () => es.close();
  }

  // ---- 歌曲流分发与音频后处理 ----

  /** 生成可直接交给 Audio / Unity / FFmpeg 的流地址。 */
  streamUrl(mediaId, quality) {
    const params = new URLSearchParams({ mediaId });
    if (quality) params.set('quality', quality);
    if (this.token) params.set('token', this.token);
    return `${this.baseUrl}/stream?${params.toString()}`;
  }

  /** 获取音频编码、MIME、长度、DRM 与后处理可用性元数据。 */
  streamInfo(mediaId, quality) {
    const qs = quality ? `?quality=${encodeURIComponent(quality)}` : '';
    return this._req(`/api/v1/stream/info/${encodeURIComponent(mediaId)}${qs}`);
  }

  /** 拉取原始音频字节（`ArrayBuffer`），供自定义 DSP 解码。 */
  async fetchStreamBytes(mediaId, quality, signal) {
    const headers = this.token ? { Authorization: `Bearer ${this.token}` } : {};
    const qs = new URLSearchParams({ mediaId });
    if (quality) qs.set('quality', quality);
    const res = await this.fetch(`${this.baseUrl}/stream?${qs.toString()}`, { headers, signal });
    if (!res.ok) throw new CPPlayerError(res.status, 'stream_error', await res.text());
    return res.arrayBuffer();
  }

  /** 一键解码为 Web Audio `AudioBuffer`，方便做 FFT / EQ / 混响 / 变速后处理。 */
  async fetchAudioBuffer(mediaId, audioContext, quality, signal) {
    const bytes = await this.fetchStreamBytes(mediaId, quality, signal);
    return audioContext.decodeAudioData(bytes);
  }

  async _req(path, { method = 'GET', body, auth = true, signal } = {}) {
    const headers = {};
    if (auth && this.token) headers.Authorization = `Bearer ${this.token}`;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const res = await this.fetch(`${this.baseUrl}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal,
    });
    const text = await res.text();
    let json = null;
    try { json = text ? JSON.parse(text) : null; } catch { /* plain text */ }
    if (!res.ok) {
      const err = json && json.error ? json.error : {};
      throw new CPPlayerError(res.status, err.code || 'http_error', err.message || text);
    }
    return json;
  }
}

function delay(ms, signal) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(resolve, ms);
    if (signal) {
      signal.addEventListener('abort', () => {
        clearTimeout(timer);
        reject(signal.reason || new DOMException('Aborted', 'AbortError'));
      }, { once: true });
    }
  });
}
