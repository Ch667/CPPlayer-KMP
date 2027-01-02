// CPPlayer 便携接入 SDK（零依赖单文件 C# 版，适用于 Unity / Godot C# / .NET 6+）
using System;
using System.Collections.Generic;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace CPPlayer.Sdk;

public sealed class CPPlayerClient : IDisposable
{
    public const int DiscoveryPort = 38087;
    public static readonly string[] DefaultGameScopes = { "catalog", "library", "playback", "control", "stream" };

    private readonly HttpClient _http;
    public string BaseUrl { get; private set; }
    public string Token { get; set; }
    public string? ClientId { get; set; }

    public CPPlayerClient(string baseUrl = "http://127.0.0.1:8080", string token = "", string? clientId = null, HttpClient? http = null)
    {
        BaseUrl = baseUrl.TrimEnd('/');
        Token = token;
        ClientId = clientId;
        _http = http ?? new HttpClient();
    }

    /// <summary>通过 UDP 探针快速发现同一 WiFi / 局域网内的 CPPlayer。</summary>
    public static async Task<List<JsonElement>> DiscoverAsync(int timeoutMs = 1500)
    {
        var found = new Dictionary<string, JsonElement>();
        using var udp = new UdpClient();
        udp.EnableBroadcast = true;
        var probe = Encoding.UTF8.GetBytes("CPPLAYER_DISCOVER");
        await udp.SendAsync(probe, probe.Length, new IPEndPoint(IPAddress.Broadcast, DiscoveryPort));

        var deadline = DateTime.UtcNow.AddMilliseconds(timeoutMs);
        while (DateTime.UtcNow < deadline)
        {
            var remain = (int)Math.Max(50, (deadline - DateTime.UtcNow).TotalMilliseconds);
            var recvTask = udp.ReceiveAsync();
            var done = await Task.WhenAny(recvTask, Task.Delay(remain));
            if (done != recvTask) break;
            try
            {
                var res = recvTask.Result;
                using var doc = JsonDocument.Parse(Encoding.UTF8.GetString(res.Buffer));
                var root = doc.RootElement.Clone();
                if (root.TryGetProperty("app", out var app) && app.GetString() == "CPPlayer" &&
                    root.TryGetProperty("deviceId", out var id))
                {
                    found[id.GetString() ?? res.RemoteEndPoint.Address.ToString()] = root;
                }
            }
            catch { /* 忽略非本协议广播 */ }
        }
        return new List<JsonElement>(found.Values);
    }

    /// <summary>发起蓝牙式弹窗配对，自动等待用户允许后保存独立设备令牌。</summary>
    public async Task<JsonElement> PairAsync(
        string clientName,
        string clientType = "game",
        string[]? scopes = null,
        bool persistent = true,
        Action<string>? onCode = null,
        CancellationToken ct = default)
    {
        var req = await SendJsonAsync("/api/v1/pair/request", HttpMethod.Post, new
        {
            clientId = ClientId,
            clientName,
            clientType,
            scopes = scopes ?? DefaultGameScopes,
            persistent,
        }, auth: false, ct);

        var requestId = req.GetProperty("requestId").GetString()!;
        var pollToken = req.GetProperty("pollToken").GetString()!;
        var pairCode = req.GetProperty("pairCode").GetString()!;
        onCode?.Invoke(pairCode);

        while (!ct.IsCancellationRequested)
        {
            await Task.Delay(1000, ct);
            var status = await SendJsonAsync(
                $"/api/v1/pair/status/{Uri.EscapeDataString(requestId)}?pollToken={Uri.EscapeDataString(pollToken)}",
                HttpMethod.Get, null, auth: false, ct);
            var s = status.GetProperty("status").GetString();
            if (s == "pending") continue;
            if (s == "approved")
            {
                if (status.TryGetProperty("token", out var tok)) Token = tok.GetString() ?? Token;
                if (status.TryGetProperty("clientId", out var cid)) ClientId = cid.GetString() ?? ClientId;
                if (status.TryGetProperty("baseUrl", out var url) && !string.IsNullOrEmpty(url.GetString()))
                    BaseUrl = url.GetString()!.TrimEnd('/');
                return status;
            }
            throw new InvalidOperationException($"CPPlayer pairing rejected: {s}");
        }
        throw new OperationCanceledException(ct);
    }

    public Task<JsonElement> PairByCodeAsync(string pairCode, string clientName, string[]? scopes = null, CancellationToken ct = default) =>
        SendAndStoreTokenAsync("/api/v1/pair/by-code", new
        {
            pairCode,
            clientId = ClientId,
            clientName,
            clientType = "game",
            scopes = scopes ?? DefaultGameScopes,
            persistent = true,
        }, ct);

    public Task<JsonElement> SearchAsync(string keywords, int type = 1, int limit = 20, CancellationToken ct = default) =>
        SendJsonAsync("/api/v1/search", HttpMethod.Post, new { keywords, type, limit }, auth: true, ct);

    public Task<JsonElement> GetMyPlaylistsAsync(CancellationToken ct = default) =>
        SendJsonAsync("/api/v1/me/playlists", HttpMethod.Get, null, auth: true, ct);

    public Task<JsonElement> GetPlaylistTracksAsync(string mediaId, int limit = 100, int offset = 0, CancellationToken ct = default) =>
        SendJsonAsync($"/api/v1/playlists/{Uri.EscapeDataString(mediaId)}/tracks?limit={limit}&offset={offset}", HttpMethod.Get, null, auth: true, ct);

    public Task<JsonElement> GetDailyAsync(int limit = 30, CancellationToken ct = default) =>
        SendJsonAsync($"/api/v1/library/daily?limit={limit}", HttpMethod.Get, null, auth: true, ct);

    public Task<JsonElement> GetPlaybackAsync(CancellationToken ct = default) =>
        SendJsonAsync("/api/v1/playback", HttpMethod.Get, null, auth: true, ct);

    public Task<JsonElement> PlayAsync(CancellationToken ct = default) => SendJsonAsync("/api/v1/playback/play", HttpMethod.Post, null, true, ct);
    public Task<JsonElement> PauseAsync(CancellationToken ct = default) => SendJsonAsync("/api/v1/playback/pause", HttpMethod.Post, null, true, ct);
    public Task<JsonElement> NextAsync(CancellationToken ct = default) => SendJsonAsync("/api/v1/playback/next", HttpMethod.Post, null, true, ct);
    public Task<JsonElement> PreviousAsync(CancellationToken ct = default) => SendJsonAsync("/api/v1/playback/previous", HttpMethod.Post, null, true, ct);
    public Task<JsonElement> SeekAsync(long positionMs, CancellationToken ct = default) =>
        SendJsonAsync("/api/v1/playback/seek", HttpMethod.Post, new { positionMs }, true, ct);
    public Task<JsonElement> SetVolumeAsync(float volume, CancellationToken ct = default) =>
        SendJsonAsync("/api/v1/playback/volume", HttpMethod.Post, new { volume }, true, ct);
    public Task<JsonElement> PlayQueueAsync(string[] mediaIds, int startIndex = 0, string mode = "replace", CancellationToken ct = default) =>
        SendJsonAsync("/api/v1/playback/queue", HttpMethod.Post, new { mediaIds, startIndex, mode }, true, ct);

    public Task<JsonElement> GetStreamInfoAsync(string mediaId, string? quality = null, CancellationToken ct = default) =>
        SendJsonAsync($"/api/v1/stream/info/{Uri.EscapeDataString(mediaId)}{(quality == null ? "" : "?quality=" + Uri.EscapeDataString(quality))}", HttpMethod.Get, null, true, ct);

    /// <summary>生成带令牌的音频流地址（可直接交给 UnityWebRequestMultimedia / FMOD / FFmpeg 做后处理）。</summary>
    public string GetStreamUrl(string mediaId, string? quality = null)
    {
        var sb = new StringBuilder($"{BaseUrl}/stream?mediaId={Uri.EscapeDataString(mediaId)}");
        if (!string.IsNullOrEmpty(quality)) sb.Append($"&quality={Uri.EscapeDataString(quality)}");
        if (!string.IsNullOrEmpty(Token)) sb.Append($"&token={Uri.EscapeDataString(Token)}");
        return sb.ToString();
    }

    public async Task<byte[]> DownloadStreamAsync(string mediaId, string? quality = null, CancellationToken ct = default)
    {
        using var req = new HttpRequestMessage(HttpMethod.Get, GetStreamUrl(mediaId, quality));
        if (!string.IsNullOrEmpty(Token)) req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", Token);
        using var res = await _http.SendAsync(req, ct);
        res.EnsureSuccessStatusCode();
        return await res.Content.ReadAsByteArrayAsync(ct);
    }

    public async Task RevokeAsync(CancellationToken ct = default)
    {
        await SendJsonAsync("/api/v1/pair/revoke", HttpMethod.Post, null, true, ct);
        Token = "";
    }

    private async Task<JsonElement> SendAndStoreTokenAsync(string path, object body, CancellationToken ct)
    {
        var res = await SendJsonAsync(path, HttpMethod.Post, body, auth: false, ct);
        if (res.TryGetProperty("token", out var tok)) Token = tok.GetString() ?? Token;
        if (res.TryGetProperty("clientId", out var cid)) ClientId = cid.GetString() ?? ClientId;
        return res;
    }

    private async Task<JsonElement> SendJsonAsync(string path, HttpMethod method, object? body, bool auth, CancellationToken ct)
    {
        using var req = new HttpRequestMessage(method, BaseUrl + path);
        if (auth && !string.IsNullOrEmpty(Token))
            req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", Token);
        if (body != null)
            req.Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");
        using var res = await _http.SendAsync(req, ct);
        var text = await res.Content.ReadAsStringAsync(ct);
        if (!res.IsSuccessStatusCode)
            throw new HttpRequestException($"CPPlayer HTTP {(int)res.StatusCode}: {text}");
        using var doc = JsonDocument.Parse(string.IsNullOrWhiteSpace(text) ? "{}" : text);
        return doc.RootElement.Clone();
    }

    public void Dispose() => _http.Dispose();
}
