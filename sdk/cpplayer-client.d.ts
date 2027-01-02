export type CPPlayerScope = 'catalog' | 'library' | 'playback' | 'control' | 'stream' | 'mcp';

export const DEFAULT_GAME_SCOPES: CPPlayerScope[];

export class CPPlayerError extends Error {
  status: number;
  code: string;
  constructor(status: number, code: string, message?: string);
}

export interface TrackDto {
  mediaId: string;
  name: string;
  artist: string;
  album: string | null;
  coverUrl: string | null;
  durationMs: number;
  streamUrl: string | null;
}

export interface PlaybackDto {
  isPlaying: boolean;
  positionMs: number;
  currentIndex: number;
  qualityLevel: string | null;
  currentTrack: TrackDto | null;
  queueLength: number;
}

export interface StreamInfoDto {
  mediaId: string;
  title: string | null;
  artist: string | null;
  album: string | null;
  durationMs: number;
  codec: string | null;
  contentType: string;
  sizeBytes: number | null;
  bitrate: number | null;
  qualityLevel: string;
  supportsRange: boolean;
  drmProtected: boolean;
  audioProcessAllowed: boolean;
  streamUrl: string | null;
}

export interface PairResult {
  requestId: string;
  status: string;
  clientId?: string;
  token?: string;
  tokenType?: string;
  grantedScopes?: CPPlayerScope[];
  baseUrl?: string;
  streamBaseUrl?: string;
  apiVersion?: number;
  capabilities?: string[];
  serverName?: string;
}

export interface PairOptions {
  clientName: string;
  clientType?: 'game' | 'overlay' | 'ai' | 'desktop' | 'mobile' | 'web' | 'app';
  scopes?: CPPlayerScope[];
  persistent?: boolean;
  pollIntervalMs?: number;
  onCode?: (pairCode: string, raw: { requestId: string; expiresInSec: number }) => void;
  signal?: AbortSignal;
}

export class CPPlayerClient {
  baseUrl: string;
  token: string;
  clientId?: string;

  constructor(options?: { baseUrl?: string; token?: string; clientId?: string; fetchImpl?: typeof fetch });
  pairInfo(): Promise<any>;
  pair(options: PairOptions): Promise<PairResult>;
  pairByCode(pairCode: string, options: Omit<PairOptions, 'pollIntervalMs' | 'onCode' | 'signal'>): Promise<PairResult>;
  revoke(): Promise<{ revoked: boolean }>;

  meta(): Promise<{ app: string; apiVersion: number; capabilities: string[]; provider: any; loggedIn: boolean }>;
  search(keywords: string, options?: { type?: number; limit?: number }): Promise<{ songs: TrackDto[]; playlists: any[]; artists: any[] }>;
  track(mediaId: string): Promise<TrackDto>;
  myPlaylists(options?: { limit?: number; offset?: number }): Promise<{ items: any[]; total: number | null; hasMore: boolean }>;
  playlistTracks(mediaId: string, options?: { limit?: number; offset?: number }): Promise<{ items: TrackDto[]; total: number | null; hasMore: boolean }>;
  album(mediaId: string): Promise<any>;
  recent(limit?: number): Promise<TrackDto[]>;
  daily(limit?: number): Promise<TrackDto[]>;
  lyrics(mediaId: string): Promise<any>;

  playback(): Promise<PlaybackDto>;
  currentLyrics(): Promise<any>;
  queue(): Promise<{ currentIndex: number; items: TrackDto[] }>;
  play(): Promise<PlaybackDto>;
  pause(): Promise<PlaybackDto>;
  next(): Promise<PlaybackDto>;
  previous(): Promise<PlaybackDto>;
  seek(positionMs: number): Promise<PlaybackDto>;
  volume(volume: number): Promise<PlaybackDto>;
  mode(options: { repeatMode?: string; shuffle?: boolean }): Promise<PlaybackDto>;
  playAt(index: number): Promise<PlaybackDto>;
  playQueue(mediaIds: string[], options?: { startIndex?: number; mode?: 'replace' | 'append' | 'next' }): Promise<PlaybackDto>;
  onPlayback(callback: (state: PlaybackDto) => void): () => void;

  streamUrl(mediaId: string, quality?: string): string;
  streamInfo(mediaId: string, quality?: string): Promise<StreamInfoDto>;
  fetchStreamBytes(mediaId: string, quality?: string, signal?: AbortSignal): Promise<ArrayBuffer>;
  fetchAudioBuffer(mediaId: string, audioContext: BaseAudioContext, quality?: string, signal?: AbortSignal): Promise<AudioBuffer>;
}
