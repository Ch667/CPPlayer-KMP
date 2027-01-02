# CPPlayer 便携接入 SDK

零依赖单文件客户端，直接拷贝到你的游戏 / 桌面应用 / 网页项目即可接入 CPPlayer。

| 文件 | 适用环境 | 特性 |
|---|---|---|
| [cpplayer-client.mjs](cpplayer-client.mjs) + [cpplayer-client.d.ts](cpplayer-client.d.ts) | 浏览器 / Electron / Tauri / Node 18+ | 蓝牙式弹窗配对、Web Audio `AudioBuffer` 后处理解码、SSE 实时状态 |
| [cpplayer_client.py](cpplayer_client.py) | Python 3（纯标准库） | WiFi/局域网 UDP 发现、弹窗/配对码配对、原始音频字节流下载 |
| [CPPlayerClient.cs](CPPlayerClient.cs) | Unity / Godot C# / .NET 6+ | WiFi/局域网 UDP 发现、异步配对、音频流 URL 与字节流拉取 |

## 1. 在赛车游戏中接入（JavaScript / Web Audio 后处理）

```js
import { CPPlayerClient } from './cpplayer-client.mjs';

const cp = new CPPlayerClient({ baseUrl: 'http://127.0.0.1:8080' });

// 1. 弹出类似蓝牙配对的 6 位确认框（CPPlayer 端弹窗，用户点「允许并信任」即完成）
await cp.pair({
  clientName: 'Forza Drift Radio',
  clientType: 'game',
  onCode: (code) => console.log('请核对配对码：', code),
});

// 2. 拉取歌单或每日推荐
const daily = await cp.daily(20);
const track = daily[0];

// 3. 拉取音频并解码，接入 Web Audio 做实时 FFT / EQ / 混音后处理
const ctx = new AudioContext();
const buffer = await cp.fetchAudioBuffer(track.mediaId, ctx, 'lossless');
const source = ctx.createBufferSource();
source.buffer = buffer;
source.connect(ctx.destination);
source.start();
```

## 2. Python（WiFi 局域网自动发现）

```python
from cpplayer_client import CPPlayerClient, discover

peers = discover(timeout=1.5)
cp = CPPlayerClient(base_url=peers[0]["baseUrl"])
cp.pair("Racing Radio", on_code=lambda code, _: print("配对码:", code))
audio_bytes = cp.download_stream(cp.daily(1)[0]["mediaId"], quality="lossless")
```

## 3. Unity / Godot C#

```csharp
var cp = new CPPlayerClient("http://127.0.0.1:8080");
await cp.PairAsync("My Racing Game", onCode: code => Debug.Log($"配对码: {code}"));
var streamUrl = cp.GetStreamUrl(mediaId, quality: "lossless");
```

## 权限域（5 项精简权限）

- `catalog`：搜索、单曲/批量/专辑详情、音源列表
- `library`：我的歌单、歌单曲目、最近播放、每日推荐
- `playback`：播放状态、队列读取、歌词（当前/任意曲目）、SSE 事件
- `control`：播放/暂停/切歌/跳转/音量/模式/切下标/入队
- `stream`：歌曲流分发（`GET`/`HEAD /stream`、`/api/v1/stream/info`、Range、CORS 与后处理元数据头）
