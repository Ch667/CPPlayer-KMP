package cp.player.core.integration

import cp.player.core.BackendResult
import cp.player.core.control.LocalServerConfig
import cp.player.core.control.resolveAdvertisedHost
import cp.player.core.lyrics.TtmlSerializer
import cp.player.core.music.ArtistSummary
import cp.player.core.music.CPMediaId
import cp.player.core.music.PlaylistSummary
import cp.player.core.music.TrackSummary
import cp.player.core.music.UnifiedMusicSource
import cp.player.core.playback.LyricsState
import cp.player.core.playback.PlaybackUiState
import cp.player.core.playback.RepeatMode
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher

/**
 * 对外契约的**用例层**。
 *
 * ### 边界纪律（由 `IntegrationBoundaryTest` 扫源码钉住）
 * 本文件**只能**依赖领域模型：[UnifiedMusicSource] / [PlaybackUiState] / [LocalServerConfig]。
 * **禁止**依赖 `MusicApiService`、`provider.*`、`cache.*`。
 * 理由：能拿到 raw JSON 时，最省事的写法就是透传 —— 一旦透传，对外契约就被绑死在
 * 单个音源实现上，而音源实现是会换的。
 *
 * ### 线程约定
 * `MusicBackend.backendScope` 跑在 `Dispatchers.Main`（Android 主线程 / 桌面 EDT），
 * 队列与播放状态在它上面串行读写 —— 所以：
 * - **读** `StateFlow.value` / 调 `suspend` 的 [UnifiedMusicSource]：安全。
 * - **写**（[playbackAction]）：**必须**回到控制线程，否则会与 UI 抢状态，
 *   症状是偶发跳歌 / 队列错乱且**难以复现**。
 *
 * 写路径的落地方式是 `withContext(controlDispatcher) { … }`：
 * 用 `withContext` 而不是 `launch`，是因为 HTTP 响应需要**等动作完成**后再返回
 * （`launch` 会让响应先于动作返回，集成方拿到的状态快照就是旧的）。
 * 用 `withContext(dispatcher)` 而不是 `withContext(backendScope.coroutineContext)`：
 * 后者会把请求协程的 Job 换掉，破坏结构化并发。
 */
class IntegrationService(
    private val source: () -> UnifiedMusicSource,
    private val playbackState: () -> StateFlow<PlaybackUiState>,
    private val playbackControl: () -> IntegrationPlaybackControl,
    private val controlDispatcher: CoroutineDispatcher,
    private val availableProviders: () -> List<IntegrationProviderInfo>,
    private val activeProviderId: () -> String?,
    private val loggedIn: () -> Boolean,
    private val config: () -> LocalServerConfig,
) {

    companion object {
        /**
         * 上游没有返回某一项时的措辞。
         *
         * **刻意不说「不存在」**：领域层把「不存在」与「取数失败」都收敛成 [BackendResult.Error]，
         * 用例层无从区分。假装知道是「不存在」等于编造结论。
         */
        const val UPSTREAM_NOT_RETURNED = "上游未返回该项"
    }

    // ============ 只读：meta / providers ============

    fun meta(principal: IntegrationPrincipal = IntegrationPrincipal.Master): MetaDto {
        val cfg = config()
        val activeId = activeProviderId()
        val active = availableProviders().firstOrNull { it.id == activeId }
        val capabilities = when (principal) {
            IntegrationPrincipal.Master -> IntegrationCapabilities.of(cfg)
            is IntegrationPrincipal.Paired -> IntegrationScopes.toCapabilities(principal.client.grantedScopes)
        }

        return MetaDto(
            app = INTEGRATION_APP_NAME,
            apiVersion = INTEGRATION_API_VERSION,
            capabilities = capabilities,
            provider = active?.let { ProviderRefDto(id = it.id, name = it.name, version = it.version) },
            loggedIn = loggedIn(),
        )
    }

    fun providers(): ProvidersDto {
        val activeId = activeProviderId()
        return ProvidersDto(
            providers = availableProviders().map {
                ProviderDto(
                    id = it.id,
                    name = it.name,
                    version = it.version,
                    type = it.type,
                    active = it.id == activeId,
                )
            },
        )
    }

    // ============ 只读：search ============

    /**
     * 搜索。
     *
     * `limit` 是**本机截断**而不是上游分页：`UnifiedMusicSource.search` 没有分页参数，
     * 所以「截断」只能发生在这里。文档必须如实说明，否则集成方会以为拿到了全部结果。
     */
    suspend fun search(
        request: SearchRequestDto,
        tokenOverride: String? = null,
    ): IntegrationResult<SearchResponseDto> {
        if (request.keywords.isBlank()) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "keywords 不能为空")
        }
        val type = request.type ?: SEARCH_TYPE_SONG
        if (type !in SUPPORTED_SEARCH_TYPES) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "不支持的搜索类型：type=$type")
        }
        val limit = request.limit
        if (limit != null && limit <= 0) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "limit 必须为正数，实际 $limit")
        }

        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)

        return when (val result = source().search(request.keywords, type, null)) {
            is BackendResult.Success -> {
                val data = result.data
                IntegrationResult.Ok(
                    SearchResponseDto(
                        songs = data.songs.truncated(limit).map { it.toDto(streamFor) },
                        playlists = data.playlists.truncated(limit).map { it.toDto() },
                        artists = data.artists.truncated(limit).map { it.toDto() },
                    ),
                )
            }

            is BackendResult.Unsupported ->
                IntegrationResult.Failure(FailureKind.UNSUPPORTED, result.message)

            is BackendResult.Error ->
                IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, result.message)
        }
    }

    // ============ 只读：track ============

    suspend fun track(
        mediaId: String,
        tokenOverride: String? = null,
    ): IntegrationResult<TrackDto> = trackWith(mediaId, streamUrlResolver(tokenOverride = tokenOverride))

    private suspend fun trackWith(
        mediaId: String,
        streamFor: (String) -> String,
    ): IntegrationResult<TrackDto> {
        validateMediaId(mediaId)?.let { return it }

        return when (val result = source().getTrackDetail(mediaId)) {
            is BackendResult.Success ->
                IntegrationResult.Ok(result.data.toDto(streamFor))

            is BackendResult.Unsupported ->
                IntegrationResult.Failure(FailureKind.UNSUPPORTED, result.message)

            is BackendResult.Error ->
                IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, result.message)
        }
    }

    // ============ 只读：tracks（批量） ============

    suspend fun tracks(
        mediaIds: List<String>,
        tokenOverride: String? = null,
    ): IntegrationResult<List<TrackBatchItemDto>> {
        if (mediaIds.isEmpty()) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "mediaIds 不能为空")
        }
        if (mediaIds.size > MAX_TRACK_BATCH_SIZE) {
            return IntegrationResult.Failure(
                FailureKind.BAD_REQUEST,
                "单次最多 $MAX_TRACK_BATCH_SIZE 项，实际 ${mediaIds.size}",
            )
        }

        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)

        // 先本机判死格式，合法的才送去上游；全部畸形时一次上游请求都不发
        val invalid = HashMap<String, String>()
        val validCanonical = LinkedHashMap<String, String>()
        mediaIds.forEach { raw ->
            val kind = validateMediaId(raw)
            if (kind != null) invalid[raw] = kind.message
            else validCanonical.getOrPut(raw) { raw }
        }

        // 上游返回的是 TrackSummary，其 id 未必等于请求里的 id（大小写/规范化差异），
        // 所以按 id 建索引而不是按位置 —— 位置会因为缺失而错位。
        val found = if (validCanonical.isEmpty()) {
            emptyMap()
        } else {
            when (val result = source().getTrackDetails(validCanonical.keys.toList())) {
                is BackendResult.Success -> result.data
                    .filter { it.id.isNotBlank() }
                    .associateBy { it.id }

                // 能力缺失是**整批**的结论：换音源才有救，逐项报错只会让集成方
                // 把「这个音源做不到」误读成「这 N 首歌各自取不到」。
                is BackendResult.Unsupported -> return IntegrationResult.Failure(
                    FailureKind.UNSUPPORTED,
                    result.message,
                )

                // 临时故障则**逐项**报「上游未返回」：单项失败不整体失败，
                // 集成方仍能拿到同一批里取到的那些。
                is BackendResult.Error -> emptyMap()
            }
        }

        return IntegrationResult.Ok(
            mediaIds.map { raw ->
                invalid[raw]?.let { message ->
                    return@map TrackBatchItemDto(mediaId = raw, track = null, error = message)
                }
                val track = found[raw]
                if (track == null) {
                    TrackBatchItemDto(mediaId = raw, track = null, error = UPSTREAM_NOT_RETURNED)
                } else {
                    TrackBatchItemDto(mediaId = raw, track = track.toDto(streamFor), error = null)
                }
            },
        )
    }

    // ============ 只读：playback ============

    fun playbackStates(): StateFlow<PlaybackUiState> = playbackState()

    // ============ 只读：playback/lyrics ============

    /**
     * 当前正在播放曲目的逐字歌词（TTML 格式）与音源信息。
     */
    fun playbackLyrics(): IntegrationResult<PlaybackLyricsDto> {
        val state = playbackState().value
        val track = state.currentTrack
            ?: return IntegrationResult.Failure(FailureKind.NOT_FOUND, "当前未播放任何曲目")

        val lines = when (val l = state.lyrics) {
            is LyricsState.Success -> l.lines
            else -> emptyList()
        }

        val hasWordLevel = state.lyricsInfo?.hasWordLevel ?: lines.any { it.words.isNotEmpty() }
        val ttml = if (lines.isNotEmpty()) {
            TtmlSerializer.serialize(lines, title = track.name, artist = track.artist)
        } else {
            ""
        }
        val lrc = if (lines.isNotEmpty()) {
            TtmlSerializer.toLrc(lines)
        } else {
            ""
        }

        val friendlyName = friendlySourceName(state.sourceId, state.lyricsInfo?.source)

        return IntegrationResult.Ok(
            PlaybackLyricsDto(
                title = track.name,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                isPlaying = state.isPlaying,
                positionMs = state.positionMs,
                sourceId = state.sourceId,
                sourceName = friendlyName,
                hasWordLevel = hasWordLevel,
                ttml = ttml,
                lrc = lrc,
            ),
        )
    }

    // ============ 写：播控 ============

    /**
     * 播控写操作。
     *
     * 两道开关：`exposeDataApi` 由路由层闸门拦掉；`allowRemoteControl` 是**数据面内部**
     * 的第二道开关，只能在这里判 —— 闸门表达不了「面开了但能力没开」。
     */
    suspend fun playbackAction(
        action: String,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }

        val perform: suspend (IntegrationPlaybackControl) -> Unit = when (action) {
            PlaybackAction.PLAY -> { control -> control.play() }
            PlaybackAction.PAUSE -> { control -> control.pause() }
            PlaybackAction.NEXT -> { control -> control.next() }
            PlaybackAction.PREVIOUS -> { control -> control.previous() }
            else -> {
                val hint = PlaybackAction.DELIBERATELY_ABSENT[action]
                    ?: "不支持的动作：$action。可用动作：${PlaybackAction.SUPPORTED.joinToString(", ")}"
                return IntegrationResult.Failure(FailureKind.BAD_REQUEST, hint)
            }
        }

        val control = playbackControl()
        withContext(controlDispatcher) { perform(control) }

        // 返回**动作之后**的快照：服务端等动作执行完才返回，集成方不必再打一次 /playback
        return IntegrationResult.Ok(playback(principal))
    }

    // ============ 写：队列 ============

    /**
     * 点播 / 入队。与 [playbackAction] 同一道 `allowRemoteControl` 开关与同一条线程纪律。
     *
     * 校验全部在**动作前**完成：校验失败时队列一点都不能被改动，
     * 否则「第 7 个 id 非法」会留下一个被改了一半的队列。
     */
    suspend fun playbackQueue(
        request: QueueRequestDto,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }

        val mode = request.mode ?: QueueMode.REPLACE
        if (mode !in QueueMode.SUPPORTED) {
            return IntegrationResult.Failure(
                FailureKind.BAD_REQUEST,
                "不支持的 mode：$mode。可用：${QueueMode.SUPPORTED.joinToString(", ")}",
            )
        }
        val ids = request.mediaIds
        if (ids.isEmpty()) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "mediaIds 不能为空")
        }
        if (ids.size > MAX_TRACK_BATCH_SIZE) {
            return IntegrationResult.Failure(
                FailureKind.BAD_REQUEST,
                "mediaIds 最多 $MAX_TRACK_BATCH_SIZE 个，收到 ${ids.size} 个",
            )
        }
        ids.firstNotNullOfOrNull { validateMediaId(it) }?.let { return it }

        val startIndex = request.startIndex ?: 0
        if (mode == QueueMode.REPLACE && startIndex !in ids.indices) {
            return IntegrationResult.Failure(
                FailureKind.BAD_REQUEST,
                "startIndex 越界：$startIndex（mediaIds 共 ${ids.size} 个）",
            )
        }

        val control = playbackControl()
        try {
            withContext(controlDispatcher) {
                when (mode) {
                    QueueMode.REPLACE -> control.playQueue(ids, startIndex)
                    QueueMode.APPEND -> ids.forEach { control.addToQueue(it) }
                    // 每个都「插到当前之后」，所以要倒序插入才能保持 mediaIds 的相对顺序
                    else -> ids.asReversed().forEach { control.addNextToQueue(it) }
                }
            }
        } catch (e: UnsupportedOperationException) {
            return IntegrationResult.Failure(FailureKind.UNSUPPORTED, "当前播放内核不支持队列写入")
        }
        return IntegrationResult.Ok(playback(principal))
    }

    // ============ 只读：扩展曲库 / 歌单 / 专辑 / 歌手 / 歌词 / 队列 / 流信息 ============

    fun playback(principal: IntegrationPrincipal = IntegrationPrincipal.Master): PlaybackDto =
        playbackDto(playbackState().value, principal)

    fun playbackDto(
        state: PlaybackUiState,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): PlaybackDto = state.toDto(streamUrlResolver(tokenOverride = tokenOverrideFor(principal)))

    fun playbackQueueRead(
        tokenOverride: String? = null,
    ): PlaybackQueueDto {
        val state = playbackState().value
        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)
        val items = state.queue.take(MAX_TRACK_BATCH_SIZE).map { item ->
            TrackDto(
                mediaId = item.mediaId,
                name = item.title,
                artist = item.artist,
                album = item.album,
                coverUrl = item.coverUrl,
                durationMs = item.durationMs,
                streamUrl = item.mediaId.takeIf { it.isNotBlank() }?.let(streamFor),
            )
        }
        return PlaybackQueueDto(
            currentIndex = state.currentIndex,
            items = items,
        )
    }

    suspend fun myPlaylists(limit: Int = 50, offset: Int = 0): IntegrationResult<PagedDto<PlaylistSummaryExtDto>> {
        val safeLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val account = when (val acc = source().getCurrentAccount()) {
            is BackendResult.Success -> acc.data
            is BackendResult.Unsupported -> return IntegrationResult.Failure(FailureKind.UNSUPPORTED, acc.message)
            is BackendResult.Error -> return IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, acc.message)
        }
        val uid = account.userId?.takeIf { it.isNotBlank() }
            ?: return IntegrationResult.Failure(FailureKind.UNAUTHORIZED, "当前活跃音源未登录或无用户 ID")
        val providerId = activeProviderId().orEmpty().ifBlank { "default" }
        val userMediaId = "$providerId://user/$uid"
        return when (val res = source().getUserPlaylistPage(userMediaId, safeLimit, safeOffset)) {
            is BackendResult.Success -> IntegrationResult.Ok(
                PagedDto(
                    items = res.data.items.map { it.toExtDto(providerId) },
                    total = res.data.total,
                    limit = safeLimit,
                    offset = safeOffset,
                    hasMore = res.data.hasMore ?: (res.data.items.size >= safeLimit),
                ),
            )
            is BackendResult.Unsupported -> {
                // 回退到旧版 getUserPlaylists
                val uidLong = uid.toLongOrNull()
                    ?: return IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
                when (val fallback = source().getUserPlaylists(providerId, uidLong)) {
                    is BackendResult.Success -> {
                        val all = fallback.data
                        val slice = all.drop(safeOffset).take(safeLimit)
                        IntegrationResult.Ok(
                            PagedDto(
                                items = slice.map { it.toExtDto(providerId) },
                                total = all.size.toLong(),
                                limit = safeLimit,
                                offset = safeOffset,
                                hasMore = safeOffset + slice.size < all.size,
                            ),
                        )
                    }
                    is BackendResult.Unsupported -> IntegrationResult.Failure(FailureKind.UNSUPPORTED, fallback.message)
                    is BackendResult.Error -> IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, fallback.message)
                }
            }
            is BackendResult.Error -> IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, res.message)
        }
    }

    suspend fun playlistTracks(
        mediaId: String,
        limit: Int = 100,
        offset: Int = 0,
        tokenOverride: String? = null,
    ): IntegrationResult<PagedDto<TrackDto>> {
        validateMediaId(mediaId)?.let { return it }
        val safeLimit = limit.coerceIn(1, MAX_TRACK_BATCH_SIZE)
        val safeOffset = offset.coerceAtLeast(0)
        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)
        return when (val res = source().getPlaylistTracks(mediaId, safeLimit, safeOffset)) {
            is BackendResult.Success -> IntegrationResult.Ok(
                PagedDto(
                    items = res.data.items.map { it.toDto(streamFor) },
                    total = res.data.total,
                    limit = safeLimit,
                    offset = safeOffset,
                    hasMore = res.data.hasMore ?: (res.data.items.size >= safeLimit),
                ),
            )
            is BackendResult.Unsupported -> IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
            is BackendResult.Error -> IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, res.message)
        }
    }

    suspend fun albumDetail(
        mediaId: String,
        tokenOverride: String? = null,
    ): IntegrationResult<AlbumDetailDto> {
        validateMediaId(mediaId)?.let { return it }
        val providerId = runCatching { CPMediaId.parse(mediaId).providerId }.getOrDefault(activeProviderId().orEmpty())
        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)
        return when (val res = source().getAlbumDetail(mediaId)) {
            is BackendResult.Success -> {
                val a = res.data
                val aid = a.resourceId.ifBlank { a.id.toString() }
                IntegrationResult.Ok(
                    AlbumDetailDto(
                        mediaId = "$providerId://album/$aid",
                        id = a.id,
                        name = a.name,
                        artist = a.artistName,
                        coverUrl = a.coverUrl,
                        publishTimeMs = a.publishTimeMs,
                        company = a.company,
                        description = a.description,
                        tracks = a.tracks.map { it.toDto(streamFor) },
                    ),
                )
            }
            is BackendResult.Unsupported -> IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
            is BackendResult.Error -> IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, res.message)
        }
    }

    suspend fun libraryRecent(limit: Int = 50, tokenOverride: String? = null): IntegrationResult<List<TrackDto>> {
        val safeLimit = limit.coerceIn(1, 200)
        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)
        val account = (source().getCurrentAccount() as? BackendResult.Success)?.data
        val uid = account?.userId
        if (!uid.isNullOrBlank()) {
            val res = source().getUserRecords(uid, type = 0, limit = safeLimit)
            if (res is BackendResult.Success) {
                return IntegrationResult.Ok(res.data.take(safeLimit).map { it.toDto(streamFor) })
            }
            if (res is BackendResult.Unsupported) {
                return IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
            }
            return IntegrationResult.Failure(
                FailureKind.UPSTREAM_FAILED,
                (res as BackendResult.Error).message,
            )
        }
        return IntegrationResult.Failure(FailureKind.UNAUTHORIZED, "当前活跃音源未登录或无用户 ID")
    }

    suspend fun libraryDaily(limit: Int = 30, tokenOverride: String? = null): IntegrationResult<List<TrackDto>> {
        val safeLimit = limit.coerceIn(1, 100)
        val streamFor = streamUrlResolver(tokenOverride = tokenOverride)
        return when (val res = source().getRecommendedSongs(safeLimit)) {
            is BackendResult.Success -> IntegrationResult.Ok(res.data.take(safeLimit).map { it.toDto(streamFor) })
            is BackendResult.Unsupported -> IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
            is BackendResult.Error -> IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, res.message)
        }
    }

    suspend fun trackLyrics(mediaId: String): IntegrationResult<TrackLyricsDto> {
        validateMediaId(mediaId)?.let { return it }
        val detail = (source().getTrackDetail(mediaId) as? BackendResult.Success)?.data
        val lyrics = when (val res = source().getLyrics(mediaId)) {
            is BackendResult.Success -> res.data
            is BackendResult.Unsupported -> {
                // 回退到 getLyric 纯文本接口
                when (val plain = source().getLyric(mediaId)) {
                    is BackendResult.Success -> cp.player.core.music.TrackLyrics(lrc = plain.data)
                    is BackendResult.Unsupported -> return IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
                    is BackendResult.Error -> return IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, plain.message)
                }
            }
            is BackendResult.Error -> return IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, res.message)
        }
        return IntegrationResult.Ok(
            TrackLyricsDto(
                mediaId = mediaId,
                title = detail?.name,
                artist = detail?.artist,
                hasWordLevel = !lyrics.ttml.isNullOrBlank() || !lyrics.yrc.isNullOrBlank(),
                ttml = lyrics.ttml,
                lrc = lyrics.lrc,
                translation = lyrics.translation,
                romanization = lyrics.romanization,
            ),
        )
    }

    suspend fun streamInfo(
        mediaId: String,
        quality: String? = null,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
        tokenOverride: String? = null,
    ): IntegrationResult<StreamInfoDto> {
        validateMediaId(mediaId)?.let { return it }
        val detail = (source().getTrackDetail(mediaId) as? BackendResult.Success)?.data
        val effectiveQuality = quality?.takeIf { it.isNotBlank() }
            ?: playbackState().value.qualityLevel.ifBlank { "exhigh" }
        val songUrl = when (val res = source().getSongUrl(mediaId, effectiveQuality)) {
            is BackendResult.Success -> res.data
            is BackendResult.Unsupported -> return IntegrationResult.Failure(FailureKind.UNSUPPORTED, res.message)
            is BackendResult.Error -> return IntegrationResult.Failure(FailureKind.UPSTREAM_FAILED, res.message)
        }
        val drm = songUrl.drm != null
        val contentType = guessAudioContentType(songUrl.codec, songUrl.url)
        val host = resolveAdvertisedHost(config().bindAddress)
        val streamUrl = if (drm) {
            null
        } else {
            config().streamUrlFor(
                mediaId = mediaId,
                host = host,
                tokenOverride = tokenOverride ?: tokenOverrideFor(principal),
                quality = quality?.takeIf { it.isNotBlank() },
            )
        }
        return IntegrationResult.Ok(
            StreamInfoDto(
                mediaId = mediaId,
                title = detail?.name,
                artist = detail?.artist,
                album = detail?.album,
                durationMs = detail?.durationMs ?: 0L,
                codec = songUrl.codec,
                contentType = contentType,
                sizeBytes = songUrl.sizeBytes,
                bitrate = songUrl.bitrate,
                qualityLevel = songUrl.level.ifBlank { effectiveQuality },
                supportsRange = !drm,
                drmProtected = drm,
                audioProcessAllowed = !drm && principal.allowsScope(IntegrationScopes.STREAM),
                streamUrl = streamUrl,
            ),
        )
    }

    // ============ 内部/MCP 扩展播控 ============

    internal fun remoteControlEnabled(): Boolean = config().allowRemoteControl

    /**
     * MCP 专用播放状态切换（play/pause）。
     * 保持 REST v1 [PlaybackAction.SUPPORTED] 契约不变。
     */
    internal suspend fun togglePlayback(
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }
        val control = playbackControl()
        val currentlyPlaying = playbackState().value.isPlaying
        withContext(controlDispatcher) {
            if (currentlyPlaying) control.pause() else control.play()
        }
        return IntegrationResult.Ok(playback(principal))
    }

    internal suspend fun seekTo(
        positionMs: Long,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }
        if (positionMs < 0L) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "positionMs 不能为负数，收到 $positionMs")
        }
        val durationMs = playbackState().value.durationMs
        val target = if (durationMs > 0L) positionMs.coerceAtMost(durationMs) else positionMs
        val control = playbackControl()
        return runControlAction("seekTo", principal) { control.seekTo(target) }
    }

    internal suspend fun setVolume(
        volume: Float,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }
        if (volume.isNaN() || volume < 0f || volume > 1f) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "volume 必须在 0.0..1.0 之间，收到 $volume")
        }
        val control = playbackControl()
        return runControlAction("setVolume", principal) { control.setVolume(volume) }
    }

    internal suspend fun setPlaybackMode(
        repeatMode: RepeatMode?,
        shuffle: Boolean?,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }
        if (repeatMode == null && shuffle == null) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "repeatMode 与 shuffle 至少需提供一个")
        }
        val control = playbackControl()
        return runControlAction("setPlaybackMode", principal) {
            repeatMode?.let { control.setRepeatMode(it) }
            shuffle?.let { control.setShuffle(it) }
        }
    }

    internal suspend fun playAt(
        index: Int,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
    ): IntegrationResult<PlaybackDto> {
        ensureControlAllowed(principal)?.let { return it }
        val queueSize = playbackState().value.queue.size
        if (index !in 0 until queueSize) {
            return IntegrationResult.Failure(
                FailureKind.BAD_REQUEST,
                "index 越界：$index（当前队列共 $queueSize 首）",
            )
        }
        val control = playbackControl()
        return runControlAction("playAt", principal) { control.playAt(index) }
    }

    private fun ensureControlAllowed(principal: IntegrationPrincipal): IntegrationResult.Failure? = when (principal) {
        IntegrationPrincipal.Master -> if (!config().allowRemoteControl) {
            IntegrationResult.Failure(
                FailureKind.FACE_DISABLED,
                "未开放远程播控（allowRemoteControl=false）。请在设置「外部访问」中开启「允许远程控制播放」。",
            )
        } else {
            null
        }
        is IntegrationPrincipal.Paired -> if (!principal.client.hasScope(IntegrationScopes.CONTROL)) {
            IntegrationResult.Failure(
                FailureKind.FACE_DISABLED,
                "该设备未被授予远程播控权限（control）。请在 CPPlayer 设置页中调整权限。",
            )
        } else {
            null
        }
    }

    private suspend fun runControlAction(
        name: String,
        principal: IntegrationPrincipal = IntegrationPrincipal.Master,
        block: suspend () -> Unit,
    ): IntegrationResult<PlaybackDto> {
        try {
            withContext(controlDispatcher) { block() }
        } catch (_: UnsupportedOperationException) {
            return IntegrationResult.Failure(FailureKind.UNSUPPORTED, "当前播放内核不支持 $name")
        }
        return IntegrationResult.Ok(playback(principal))
    }

    // ============ 内部 ============

    /**
     * 对已配对设备返回 `""`，防止把主令牌泄漏给独立配对客户端；
     * 若调用方在 HTTP 层显式提供了自己的设备令牌，则由调用方传入 `tokenOverride`。
     */
    private fun tokenOverrideFor(principal: IntegrationPrincipal): String? = when (principal) {
        IntegrationPrincipal.Master -> null
        is IntegrationPrincipal.Paired -> ""
    }

    /**
     * 本机流地址解析器。
     *
     * **绝不能**下发上游签名 URL 或 cookie —— 只给本机 `/stream`，由服务端负责带上
     * 凭据去上游取字节。这是「响应里永远不会出现上游凭据」这条纪律的落点。
     */
    private fun streamUrlResolver(tokenOverride: String? = null): (String) -> String {
        val cfg = config()
        // 绑定 0.0.0.0 时要广播成**真实网卡地址**：0.0.0.0 不是可连接地址，
        // 把它下发下去，集成方拿到的是一个自己连不上的 URL。
        val host = resolveAdvertisedHost(cfg.bindAddress)
        return { mediaId -> cfg.streamUrlFor(mediaId, host, tokenOverride = tokenOverride) }
    }

    /** @return 非法时返回失败结果，合法时返回 null。 */
    private fun validateMediaId(mediaId: String): IntegrationResult.Failure? {
        if (mediaId.isBlank()) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "mediaId 不能为空")
        }
        if (!isValidMediaId(mediaId)) {
            return IntegrationResult.Failure(FailureKind.BAD_REQUEST, "mediaId 格式非法：$mediaId")
        }
        return null
    }

    /**
     * mediaId 是否是 `{providerId}://{resourceType}/{resourceId}`。
     *
     * 判据直接复用 [CPMediaId.parse]：**不在这里另写一份正则**。
     * 两份格式判定必然漂移，症状是「路由层放行的 id，下游 parse 时抛异常」——
     * 而这种异常会在最意想不到的地方（播放内核）冒出来。
     */
    private fun isValidMediaId(mediaId: String): Boolean {
        val parsed = runCatching { CPMediaId.parse(mediaId) }.getOrNull() ?: return false
        return parsed.providerId.isNotBlank() && parsed.resourceId.isNotBlank()
    }

    private fun <T> List<T>.truncated(limit: Int?): List<T> =
        if (limit == null || limit >= size) this else take(limit)

    private fun PlaybackUiState.toDto(streamFor: (String) -> String = streamUrlResolver()): PlaybackDto = PlaybackDto(
        isPlaying = isPlaying,
        positionMs = positionMs,
        currentIndex = currentIndex,
        qualityLevel = qualityLevel,
        currentTrack = currentTrack?.toDto(streamFor),
        queueLength = queue.size,
    )

    private fun PlaylistSummary.toExtDto(providerId: String): PlaylistSummaryExtDto {
        val pid = resourceId.ifBlank { id.toString() }
        return PlaylistSummaryExtDto(
            mediaId = "$providerId://playlist/$pid",
            id = id,
            name = name,
            coverUrl = coverUrl,
            trackCount = trackCount,
            creatorName = creatorName,
        )
    }

    private fun guessAudioContentType(codec: String?, url: String): String {
        val norm = codec?.trim()?.lowercase().orEmpty()
        val ext = url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        return when {
            norm.contains("flac") || ext == "flac" -> "audio/flac"
            norm.contains("wav") || norm.contains("pcm") || ext == "wav" -> "audio/wav"
            norm.contains("ogg") || norm.contains("vorbis") || ext == "ogg" -> "audio/ogg"
            norm.contains("opus") || ext == "opus" -> "audio/opus"
            norm.contains("aac") || ext == "aac" -> "audio/aac"
            norm.contains("alac") || norm.contains("m4a") || norm.contains("mp4") ||
                ext == "m4a" || ext == "mp4" -> "audio/mp4"
            norm.contains("ape") || ext == "ape" -> "audio/x-ape"
            else -> "audio/mpeg"
        }
    }

    private fun TrackSummary.toDto(streamFor: (String) -> String): TrackDto = TrackDto(
        mediaId = id,
        name = name,
        artist = artist,
        album = album,
        coverUrl = coverUrl,
        durationMs = durationMs,
        // 没有可播 id 就别给地址：给一个必然 404 的地址比给 null 更糟
        streamUrl = id.takeIf { it.isNotBlank() }?.let(streamFor),
    )

    private fun PlaylistSummary.toDto(): PlaylistDto = PlaylistDto(
        id = id,
        name = name,
        coverUrl = coverUrl,
        trackCount = trackCount,
        creatorName = creatorName,
    )

    private fun ArtistSummary.toDto(): ArtistDto = ArtistDto(
        id = id,
        name = name,
        avatarUrl = avatarUrl,
    )

    private fun friendlySourceName(sourceId: String?, lyricsSource: String?): String {
        if (!lyricsSource.isNullOrBlank() && lyricsSource != "Unknown") {
            return lyricsSource
        }
        return when (sourceId?.lowercase()) {
            "netease" -> "网易云音乐"
            "qq" -> "QQ音乐"
            "kugou" -> "酷狗音乐"
            "kuwo" -> "酷我音乐"
            "bilibili" -> "哔哩哔哩"
            "migu" -> "咪咕音乐"
            "spotify" -> "Spotify"
            "amll" -> "Apple Music TTML"
            "local" -> "本地曲目"
            null, "" -> "CPPlayer"
            else -> sourceId
        }
    }
}

/**
 * 已加载音源（对外视图）。
 *
 * @property type 实现类型（`JNI` / `BINARY` / `WEBSOCKET` / `HTTP`）。
 */
data class IntegrationProviderInfo(
    val id: String,
    val name: String,
    val version: String,
    val type: String,
)

// ============ 结果类型 ============

/**
 * 用例层结果。
 *
 * 用 sealed 而不是抛异常：**每一种失败都对应一种 HTTP 处置**，
 * 让它们在类型里显式可见，调用方就漏不掉分支。
 */
sealed interface IntegrationResult<out T> {
    data class Ok<out T>(val value: T) : IntegrationResult<T>

    data class Failure(val kind: FailureKind, val message: String) : IntegrationResult<Nothing>
}

/**
 * 失败分类 → HTTP 状态码 + 对外错误码 的**唯一映射表**。
 *
 * 放在 `commonMain` 而不是路由层：`ktor-server-*` 只在 `jvmMain`，
 * 路由层没有 Ktor 类型可用；反过来把状态码写死在路由层，这张表就没法单测了。
 */
enum class FailureKind(val httpStatus: Int, val errorCode: String) {
    /** 客户端参数错误。**本机**就能判死，不该去碰上游。 */
    BAD_REQUEST(400, ApiErrorCodes.BAD_REQUEST),

    /** 令牌缺失或不匹配。 */
    UNAUTHORIZED(401, ApiErrorCodes.UNAUTHORIZED),

    /**
     * 端点存在但**当前配置下不可用**（开关关着）。
     *
     * 与 [NOT_FOUND] 的区别：这个是「引导用户去开开关」，那个是「还没实现，等升级」。
     */
    FACE_DISABLED(403, ApiErrorCodes.FACE_DISABLED),

    /**
     * 资源不存在。
     *
     * ⚠️ **当前无产出路径**：领域层把「不存在」与「取数失败」收敛成同一种
     * [BackendResult.Error]，用例层无从区分，所以实际表现是 [UPSTREAM_FAILED]。
     * Phase 4 补齐领域层的错误分类后启用。
     */
    NOT_FOUND(404, ApiErrorCodes.NOT_FOUND),

    /** 音源**能力缺失**（换音源），不是临时故障。 */
    UNSUPPORTED(501, ApiErrorCodes.UNSUPPORTED),

    /** 上游临时故障（可重试）。 */
    UPSTREAM_FAILED(502, ApiErrorCodes.UPSTREAM_FAILED),

    /** 未预期的内部错误。 */
    INTERNAL(500, ApiErrorCodes.INTERNAL),
    ;

    override fun toString(): String = "${name}(http=$httpStatus, code=$errorCode)"
}
