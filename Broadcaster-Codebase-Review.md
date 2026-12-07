# MCXboxBroadcast codebase review and implementation plan

## 1. Executive Summary

The shared Java core keeps Xbox session behavior consistent across Standalone and Geyser, and the current branch has a tested RTA renewal path that preserves the active session. The highest-priority risks are sub-account storage operations that lack a verified directory boundary and a showcase update that deletes unrelated account media. The largest reliability gains come from making session and sub-account state transitions explicit, preserving durable data across failures, and coordinating retries across each account's tasks. Existing PRs cover several transport, packaging, and startup defects, so their validated portions are good starting points for the planned patches. The offline build passed for both distributions, and the local RTA probe passed, while Gradle discovered zero tracked tests.

**Review basis.** Reviewed the tracked tree at `9ffd57288bfbb9de69b5b1ad165dcd5cd6b10c90` on `codex/rta-connection-lifecycle`, including 57 Java files, protocol models and adapters, the SQLite history schema, config migrations through version 9, build logic, packaging, deployment resources, workflows, and README. Compared relevant sibling changes and checked upstream `master` at `dc6cf4e` and the linked PR states on December 7, 2026. Generated files, runtime data and credentials, vendored code, and release assets were outside the detailed review. Manager is an external integration. Its source and public API consumers were unavailable for verification.

**Validation performed.** Windows Gradle 9.2.1 offline `--rerun-tasks build` with JDK 21 and the build-logic JDK 17 toolchain passed and produced both Shadow JARs. All three Gradle `test` tasks were `NO-SOURCE`. Resolved dependency reports and packaged entries for both artifacts were inspected. An OSV version query covered 33 Maven coordinates from packaged metadata and selected resolved inputs. The cached `RtaLifecycleProbe` passed against the rebuilt Standalone JAR for renewal, rollback, subscriptions, recovery, backoff, polling and shutdown. Source findings identify runtime consequences separately from observed results. Live Xbox/Geyser/Bedrock, Linux/ARM64, publication, and external Manager integration were untested. Coverage of host-provided and metadata-free dependencies remains incomplete. [OSV](https://osv.dev/)

**Source paths.** `C/` means `core/src/main/java/com/rtm516/mcxboxbroadcast/core/`, `G/` means `bootstrap/geyser/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/geyser/`, and `S/` means `bootstrap/standalone/src/main/java/com/rtm516/mcxboxbroadcast/bootstrap/standalone/`. References describe the reviewed revision. `CP` markers reference validation checkpoints in §8.

## 2. Prioritized Action Items

### P0 · Critical data loss, security or stability

#### P0-01 · Confine sub-account writes and cleanup to account-owned files

- **Affected** `C/storage/FileStorageManager.java` (`subSession`, `cleanup`), `C/SessionManager.java` (`startSubSession`, `removeSubSession`, `deleteSubSessionCache`, saved IDs), `G/MCXboxBroadcastExtension.java` and `S/StandaloneLoggerImpl.java` (`accounts`).
- **Problem and impact** Console IDs and persisted IDs reach `Paths.get(cacheFolder, id)` directly. The resulting storage can create and write folders and recursively enumerate them for deletion without verifying that they belong to that sub-account. A mistaken ID can affect the primary cache, config, or sibling data. Console access is already guarded in Geyser. The destructive storage boundary is the issue.
- **Fix** Validate IDs on input and load and enforce canonical account-root containment, link handling, and an account-owned deletion boundary at storage. Preserve valid existing paths and surface rejected IDs or cleanup failures. Delete only owned artifacts and remove an empty account directory when safe.
- **Dependencies / related / risk / validation / owner** TEST-01 / P1-01 / medium, old IDs and filesystem differences / CP1 with saved IDs, isolated temp directories, account files and unrelated sentinels / **PATCH-01**.

#### P0-02 · Preserve unrelated Xbox gallery media during showcase updates

- **Affected** `C/GalleryManager.java` (`setShowcase`, `uploadImage`, `deleteImage`), `C/SessionManagerCore.java` (`createSession`), `README.md` (Custom Image).
- **Problem and impact** Once a matching or uploaded ID is obtained, `setShowcase` calls `deleteImage` for every other returned image. No ownership or previous-upload check protects other media, and delete results are ignored. Adding the documented screenshot can permanently remove unrelated account media if present in the gallery result.
- **Fix** Remove the broad cleanup. Preserve featured-image behavior using the supported service operation or upload flag. Limit any retirement to an explicitly identified Broadcaster-owned item after confirmed replacement, only if the API requires it and ownership can be verified. Give operators a clear outcome when the service cannot confirm a new featured image.
- **Dependencies / related / risk / validation / owner** TEST-01 / P2-01 / medium, external gallery semantics / CP1 fake responses assert unrelated image IDs are untouched; verify display with a disposable account before claiming the live flow works / **PATCH-02**.

### P1 · Reliability, correctness, performance or usability

#### P1-01 · Commit caches and saved sub-account IDs atomically

- **Affected** `C/storage/FileStorageManager.java` (`write`), `C/AuthManager.java` (`saveToCache`, invalid-grant handling), `C/SessionManager.java` (`savedSubSessions`, `updateSavedSubSessions`, `removeSubSession`).
- **Problem and impact** Direct overwrite can leave truncated JSON after interruption, and `savedSubSessions` conflates failed reads with empty storage while JSON `null` can escape as an NPE. `updateSavedSubSessions` reports success after a write error, allowing `removeSubSession` to delete the cache and announce success while the saved ID survives and comes back on restart.
- **Fix** Replace JSON from a same-directory temp file using atomic replacement where supported and explicit failure handling. Treat absent, empty and unreadable/corrupt lists distinctly. Preserve the last usable state, serialize persistence changes, and tie success and destructive follow-up to the actual durable result. Keep the existing filenames and intentional invalid-grant reset behavior.
- **Dependencies / related / risk / validation / owner** TEST-01 / P0-01, P1-08 / medium, compatibility and failure ordering / CP1 old files, JSON null, simulated write failure, cache preservation and restart / **PATCH-01**.

#### P1-02 · Make Xbox authentication single-owner and fail explicitly

- **Affected** `C/AuthManager.java` (`initialise`, `getManager`, `refreshTokens`, listener setup and profile accessors), `C/SessionManagerCore.java` (`init`, `getTokenHeader`, `getMCTokenHeader`).
- **Problem and impact** Initialization assigns the manager before refresh succeeds, swallows several failures, then `getManager` proceeds to refresh or return it. Uninitialized access can produce a secondary NPE. Concurrent entry or reinitialization can attach duplicate cache/device listeners. Credential access also refreshes XSTS, PlayFab and profile even when a caller requires one token, increasing failure coupling. Age verification and user cancellation are inconsistently propagated.
- **Fix** Publish readiness only after the required authentication steps, preserve typed failure and interruption, register one listener per manager generation, and request credentials at their use sites after initial readiness. Retain v4 migration and a single deliberate invalid-grant re-login. Follow age-verification requirements and surface the legitimate next step through both launchers.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-01 / P1-03, P1-04, P1-11 / high, cache and refresh callbacks / CP2 cached/v4/fresh login, cancellation, typed failure, one callback per refresh, retained cache on transient failure / **PATCH-04**.

#### P1-03 · Isolate Geyser authentication HTTP selection and response decoders

- **Affected** `bootstrap/geyser/build.gradle.kts` (Shadow rules and dependencies), `gradle/libs.versions.toml`, `C/AuthManager.java` (`MinecraftAuth.createHttpClient` call sites).
- **Problem and impact** Current relocation covers MinecraftAuth and Commons HTTP but the packaged code still probes optional host HTTP transports and lacks the decoder isolation in PR #424. Extension authentication can fail depending on the host classpath or response encoding. The earlier branch has focused packaged checks. This review verified the baseline artifact and branch diff, with real host startup pending.
- **Fix** Reuse the combined #424 approach or a simpler compatible equivalent. Retain auth-client settings and licensing notices. Verify resolved class owners and decoding from the actual extension artifact.
- **Dependencies / related / risk / validation / owner** TEST-01 / P1-02, P2-03 / medium, Shadow and host boundaries / CP2 packaged auth transport and codec checks, Geyser sign-in smoke / **PATCH-03**. [Upstream PR #424](https://github.com/MCXboxBroadcast/Broadcaster/pull/424)

#### P1-04 · Give each bootstrap generation a consistent startup and stop path

- **Affected** `G/MCXboxBroadcastExtension.java` (`restart`, events, `createSession`, `tick`), `S/StandaloneMain.java` (`main`, `createSession`, `restart`, `updateSessionInfo`), `S/StandaloneLoggerImpl.java` (`runCommand`), `C/ExpandedSessionInfo.java` and `C/SessionManagerCore.java` (server details and authenticated fallback).
- **Problem and impact** Both launchers can resolve an empty MOTD via `getGamertag` before auth. Geyser tasks re-read mutable `sessionManager` across restart, early shutdown dereferences an absent manager, and ping callbacks publish four mutable fields separately. A stale tick/init can target a replacement manager, or an exception can silently stop periodic work. Standalone `System.exit` has no explicit manager teardown hook. Console parsing also indexes past missing arguments.
- **Fix** Reuse the post-auth naming change in #427. Capture the generation per task, close partial launches and stop exactly once, publish a whole MOTD/count snapshot, and keep commands available with explicit readiness and usage feedback. Preserve static details when configured and retain the last valid queried values when fallback is disabled.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-04–06 / P1-05, P1-08 / high, platform lifecycle / CP4 blank/MOTD passthrough, startup failure, concurrent restart/stop, old tick, command arity, status recovery / **PATCH-07**. [Upstream PR #427](https://github.com/MCXboxBroadcast/Broadcaster/pull/427)

#### P1-05 · Resolve the actual NetherNet TCP endpoint and diagnose status separately

- **Affected** `G/MCXboxBroadcastExtension.java` (`onPostInitialize`), `S/StandaloneMain.java` (`main`, `updateSessionInfo`), `C/configs/CoreConfig.java`, `C/configs/ConfigLoader.java`, `C/ping/PingUtil.java`, `C/nethernet/HttpRelaySignaling.java` (`targetString`).
- **Problem and impact** Geyser auto-port always uses the Bedrock listener port even when the HTTP signaling TCP port differs. Port strings are parsed in two launchers with no common range validation. A missing pong and an unreachable signaling route both present as ping failures, making a reachable join route look broken and complicating diagnosis.
- **Fix** Reuse #428's endpoint and probe logic. Use the effective Geyser signaling port with listener fallback where indicated, validate explicit config/JVM overrides before authentication, preserve documented standalone defaults and precedence, and distinguish HTTP join reachability from status availability. Display the effective endpoint without logging credentials or raw payloads.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-05 and PATCH-06 for relay/log call-site integration / P1-04, P2-05 / medium, Geyser snapshot configuration API / CP4 loopback probe, missing status, refused TCP, custom TCP/UDP ports, IPv4/IPv6 and overrides / **PATCH-07**. [Upstream PR #428](https://github.com/MCXboxBroadcast/Broadcaster/pull/428)

#### P1-06 · Recover NetherNet promptly while keeping a healthy RTA session

- **Affected** `C/SessionManagerCore.java` (`checkConnection`, `refreshSession`, `recoverSession`, `renewRtaWebsocket`, `setupNetherNet`), `C/RtaWebsocketClient.java`, `C/nethernet/HttpRelaySignaling.java` (transport close).
- **Problem and impact** The baseline discovers dead signaling on a later session update or renewal and performs full recreation. Recovery and token-refresh work can overlap logically, and session writes discard status and retry hints. A transient signaling loss can leave join unavailable, churn healthy sockets and sub-account memberships, and prolong rate limiting.
- **Fix** Evaluate fork PR #1 as the implementation base. Use one recovery owner, fresh signaling after terminal failure, TURN-ready validation, targeted connection republish only when needed, and a full-recovery fallback. Preserve the 90-minute RTA deadline across targeted repair and retain health polling as a missed-event fallback. Honor retry hints and bounded backoff across session mutations. Keep timeout causes and shutdown delivery clear, drawing on #426 for concise Geyser timeout logging during bootstrap integration.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-04 / P1-13, P1-07, P1-14 / high, asynchronous publication / CP3 deterministic transport replacement, cooldown, renewal, missed callback and shutdown / **PATCH-05**. [Fork PR #1](https://github.com/Crosis47/Broadcaster/pull/1) · [RTA PR #413](https://github.com/MCXboxBroadcast/Broadcaster/pull/413) · [Timeout PR #426](https://github.com/MCXboxBroadcast/Broadcaster/pull/426)

#### P1-07 · Validate session and social responses before consuming them

- **Affected** `C/SessionManagerCore.java` (`publishSession`, `socialSummary`, `updatePresence`), `C/SessionManager.java` (`writeSession`, `updateNonces`, `listSessions`), `C/RtaWebsocketClient.java` (`onMessage`), `C/models/ws/MessageType.java`.
- **Problem and impact** Handle success is parsed before status is checked, membership reads assume `members` and nested fields, and social summary can return null or a false zero for an error payload. RTA indexes and casts unchecked frames and switches on a nullable message type. Periodic presence logs success after failures and allows nonpositive heartbeat delays. A response-shape change or transient failure can stop a task, misreport friends, or cause rapid presence retries.
- **Fix** Validate status, then required shape and values. Keep cause, interruption, readable status and bounded diagnostics. Treat unavailable counts explicitly, ignore optional/unknown RTA frames safely, verify subscription acknowledgement before readiness, and schedule sensible presence delays with truthful logging. Keep the existing protocol models where public or serialized.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-05 / P1-14, P2-04 / medium, tolerant wire parsing / CP3 scripted status/shape variations, a later good response, expected and unknown RTA frames / **PATCH-06**.

#### P1-08 · Give each sub-account login, retry and removal one owner

- **Affected** `C/SessionManager.java` (`startSubSession`, `scheduleSubSessionRetry`, `removeSubSession`, `shutdown`), `C/SubSessionManager.java`, `C/SessionManagerCore.java` (future ownership), `C/FriendManager.java` (`initAutoFriend`, queue scheduling).
- **Problem and impact** Check-then-put and `remove(id)` can allow an old login to remove a replacement's pending entry or promote stale state after a remove/re-add. Login work may block indefinitely across IDs. In the success path, a void `init()` can return after an auth stop and still be promoted. Sub-accounts share the parent scheduler but their presence and friend tasks are untracked, so removal can leave work and credentials active. Completion takes the pending-map lock then the parent lock for persistence, while rotation can invoke shutdown while holding the parent lock.
- **Fix** Reserve an attempt atomically and check its identity at completion, retry and cleanup. Coordinate add/remove/shutdown and persistence in one lock order, bound concurrent login work without losing saved IDs, cancel account-owned timers and HTTP work where supported, and keep stale generations isolated. Preserve re-auth behavior for saved accounts.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-01, PATCH-04–07 / P1-09, P1-10 / high, concurrency and storage ownership / CP5 barrier-driven races, cancellation, stale retry, clean restart, saved and new account paths / **PATCH-08**.

#### P1-09 · Serialize friend mutations and apply bounded retry policy

- **Affected** `C/FriendManager.java` (`get`, `add`, `remove`, `callInternalProcess`, `internalProcess`, `acceptPendingFriendRequests`, `lastFriendCache`).
- **Problem and impact** Two callers can schedule simultaneous drains and a late result can discard a newer intent. Delay defaults to zero on transient errors and on 429 without a header, and parsing a date-style or malformed `Retry-After` can abort the worker. Polling plus RTA can overlap. A mutable `ArrayList` cache is replaced and changed from different threads. Errors can be treated as authoritative empty friends lists.
- **Fix** Use one owned drain with one current intent per XUID, conditional completion, snapshot cache state, and coalesced requests. Validate status and JSON before committing observations. Honor valid retry hints, apply bounded backoff for transient failures, surface permanent failures without hot-looping, and preserve independent add/remove treatment where verified. Integrate with sub-account cancellation.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-08 / P1-10 / high, mutation sequencing / CP5 split add/remove responses, newer intents, repeated 429 and permanent errors, concurrency and stop / **PATCH-09**.

#### P1-10 · Preserve expiry history until all applicable removals finish

- **Affected** `C/SessionManager.java` (`expireFriends`, saved/active sub-account handling), `C/FriendManager.java` (successful add/remove), `C/storage/FileStorageManager.java` (history writes), `C/nethernet/HttpRelaySignaling.java` (`recordJoin`).
- **Problem and impact** Each successful removal clears globally shared last-seen state before other accounts are done. Partial failure or a restart can reinitialize the expiry timer for a still-friended account. Checking only `pendingSubSessions` misses a saved account during its retry delay, when it may be mistaken for an ordinary friend. Queued expiry can also race a fresh sighting. Relay records the offer answer as activity, with no proof a player completed login.
- **Fix** Preserve the cutoff across partial completion, protect every known managed account, and recheck activity at the point where an expiry intent is accepted for sending. Keep validated relayed joins as the documented signal for Standalone. Evaluate authoritative Geyser events separately once actual semantics are confirmed. Record partial failure explicitly and preserve manual friend operations.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-08–09 / P2-02 / high, cross-account state / CP5 partial failure/restart, offline managed IDs, fresh activity, duplicates, expiry disabled / **PATCH-10**.

#### P1-11 · Keep webhook failures from interrupting login or friend processing

- **Affected** `C/notifications/BaseNotificationManager.java`, `C/notifications/SlackNotificationManager.java` (`sendNotification`), `C/AuthManager.java` (device callback), `C/configs/CoreConfig.java` (notification templates).
- **Problem and impact** Formatting occurs before the enabled check. A bad format string, bad URI or request-building failure can escape into auth and friend handling. JSON escapes only newlines, HTTP is synchronous and unbounded, a client is allocated for each call, non-2xx is ignored, and failure logging includes the original message with potential device codes.
- **Fix** Gate formatting on enabled state, serialize via Gson, reuse a bounded client and apply explicit connect/request limits, handle non-2xx without leaking code, webhook URI, or raw message, and preserve cancellation. Keep Slack/Discord compatibility and local operator sign-in instructions. Document the sensitivity of enabling device-code forwarding.
- **Dependencies / related / risk / validation / owner** TEST-01 / P1-02 / medium, template compatibility / CP2 disabled malformed settings, quotes and newlines, sink failure, request deadlines, redacted logs / **PATCH-04**.

#### P1-12 · Make release publishing truthful and panel installs failure-safe

- **Affected** `.github/workflows/release.yml` (`getPreviousBuild`, tag and publish jobs), `build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.modrinth-uploading-conventions.gradle.kts`, `build-logic/src/main/kotlin/geyserversions.kt`, `egg-m-c-xbox-broadcast.json` (install script).
- **Problem and impact** Release versions are derived from the latest tag without serializing concurrent release runs. The tag is pushed before later publication steps. Modrinth uses `failSilently` and falls back to a fixed compatibility version when fetching a mutable external catalog fails. The panel installer downloads straight into the configured JAR filename and lacks HTTP-failure checking, allowing an error or failed transfer to replace a working artifact.
- **Fix** Serialize master release runs, select and validate the numeric version and define same-version recovery after a partial publish. Publish compatibility metadata verified for that build and make publishing failures visible. For the panel, validate the filename, download to a temporary file, require a successful artifact fetch, and replace only after validation. Preserve artifact names and release channels.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-03 / P2-03 / medium, release automation and reinstall / CP6 workflow validation and local installer/retry dry runs / **PATCH-11**.

#### P1-13 · Own pending and active relay resources through cancellation

- **Affected** `C/nethernet/HttpRelaySignaling.java` (`dispatchSignalToPipeline`, `flush`, `close`, `PendingOffer`), `C/SessionManagerCore.java` (`shutdownNetherNet`).
- **Problem and impact** The pending map is keyed by connection ID alone, while candidates and cancellation come from a sender as well. An offer is removed before an HTTP relay starts, and `close()` has no reference to those active clients. Timers and mutable candidates can interleave with shutdown. Stale callbacks can update history or try to send after shutdown, and relay I/O can outlive the owning session.
- **Fix** Scope negotiation state to sender and connection, confine mutable offer state to its owner, track in-flight clients and guard terminal callbacks, and close timers and HTTP resources on replacement, timeout, failure and shutdown. Retain the 500 ms quiet/3 s cap and IPv6 behavior. Reuse relevant #430 and fork recovery work and avoid eager resolution of unused extension classes during idle teardown.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-04 / P1-06 / high, cross-event-loop ownership / CP3 concurrent normal negotiations, one terminal result and in-flight shutdown with local fixtures / **PATCH-05**. [Upstream PR #430](https://github.com/MCXboxBroadcast/Broadcaster/pull/430)

#### P1-14 · Publish nonces and rollover state only when consistent

- **Affected** `C/SessionManager.java` (`updateNonces`, `checkMemberCount`, `rotateSession`, `closeSession`, `onSessionCreated`), `C/SessionManagerCore.java` (`publishSession`, `renewRtaWebsocket`), `C/SubSessionManager.java` (`getSessionId`, `writeSession`).
- **Problem and impact** The nonce map is updated before the corresponding publish succeeds. A later unchanged roster does not retry that failed nonce write via the same path. Rotation changes the exposed session ID and clears nonces before confirming the handle, then relies on restart for certain failures. Primary and sub-accounts can observe a mixed ID/handle/connection during rotation, and a failed sub-account rejoin has no targeted retry. Normal periodic writes may repair some failures, after a join delay.
- **Fix** Track pending versus acknowledged nonce state, recheck roster safely, stage the replacement before switching the visible session identity, and make rollback/republish explicit for partial API success. Publish a consistent parent reference to sub-accounts and retry failed rejoins within the existing recovery/rate coordinator. Reuse the same post-publication handling for rotation and recovery, preserve the member threshold and grace period.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-05 / P1-07, P1-08 / high, multi-step remote writes / CP3 failed write and unchanged roster, staged handle, grace/close, partial rejoin and RTA renewal / **PATCH-06**.

### P2 · Technical debt and structural improvements

#### P2-01 · Decouple and bound gallery synchronization

- **Affected** `C/GalleryManager.java` (`getImages`, `getImage`, `getImageHash`, `setShowcase`), `C/SessionManagerCore.java` (`createSession` and recovery).
- **Problem and impact** Full recreation can re-list and fetch each image before session publication. Image fetch attaches an MC credential to a URL supplied by the gallery response. Results and bytes are weakly validated, and casting the raster buffer assumes byte-backed images. Invalid images can block session startup or increase recovery time and egress.
- **Fix** Make optional image sync independent of session availability, cap work, compare supported decoded images or authoritative metadata, restrict credentialed destinations and redirect behavior to approved origins, and use one refresh per relevant image/account change with bounded retry. Verify the allowed CDN/auth contract before changing existing URLs or request auth.
- **Dependencies / related / risk / validation / owner** TEST-01 / P0-02, P1-06 / medium, service/CDN semantics / CP1 corrupt image and roster responses, memoization and request counts, destination policy and failed showcase with healthy session / **PATCH-02**.

#### P2-02 · Make SQLite history lifecycle and access explicit

- **Affected** `C/storage/FileStorageManager.java` (`SqlitePlayerHistoryStorage`, `playerHistory`, `subSession`), `C/storage/StorageManager.java`, both launchers' storage ownership.
- **Problem and impact** The root opens a connection with no close path and sub-accounts share it across async work. Each method interpolates the XUID into SQL, and expiry performs a read per friend including friends duplicated across accounts. Repeated restarts retain resources. The indexed primary key already supports lookup.
- **Fix** Close once at root shutdown after work drains, preserve sub-account sharing without closing it from a child, bind XUID parameters, close JDBC objects, and serialize or transact access for consistent expiry. Reuse expiry observations within a sweep. Batch reads and writes only if statement counts and latency justify it on the existing schema.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-07–09 / P1-10 / medium, database ownership and timing / CP5 real temporary SQLite with existing schema, restart, preserved rows and baseline statement counts / **PATCH-10**.

#### P2-03 · Check actual shipped dependencies and make the build reproducible

- **Affected** `gradle/libs.versions.toml`, `core/build.gradle.kts`, `bootstrap/geyser/build.gradle.kts`, `build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.java-conventions.gradle.kts`, `gradle/wrapper/gradle-wrapper.properties`, both Shadow artifacts and `bootstrap/standalone/src/main/resources/log4j2.xml`.
- **Problem and impact** Repository-wide `mavenLocal()` and changing snapshots allow resolution drift. The wrapper ZIP lacks a pinned checksum, and source compatibility alone does not prevent newer JDK API use in Java 17-targeted modules. Both JARs contain Netty HTTP codec metadata for `4.1.130.Final`, an affected version for the HTTP client response advisory linked below. Cached transport bytecode installs `HttpClientCodec` for the authenticated Xbox WebSocket. Which classes a live Geyser host resolves and whether the advisory can affect normal Broadcaster use remain unverified. The transport uses V13 over verified TLS and uses JDK HTTP for the direct join/status endpoint. Standalone also ships affected versions of Log4j and JLine. Its stock config uses `PatternLayout` and does not configure `SocketAppender` or JLine `HISTORY_IGNORE`. OSV matches for other Netty features, such as server-side request handling, PROXY protocol, SPDY and compression, need reachability checks. The checked Java-WebSocket hostname advisory ends at 1.4.1, below the resolved 1.5.3.
- **Fix** Verify both runtime graphs, JAR contents and host-provided classes against current advisories, update affected libraries with compatible fixes and test each shipped platform. Make local artifacts opt-in, pin the wrapper checksum and resolve changing inputs from known versions where supported, enforce the promised Java API baseline, and document intentional snapshot use.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-03 / P1-12 / medium, native and hosted runtime compatibility / CP6 runtime dependency insight, advisory reachability, build and classloading / **PATCH-11**. [Netty HTTP client advisory](https://github.com/advisories/GHSA-57rv-r2g8-2cj3) · [Apache Log4j security advisories](https://logging.apache.org/log4j/2.x/security.html) · [JLine advisory](https://github.com/advisories/GHSA-5q95-hrpc-m3w3) · [Java-WebSocket advisory](https://github.com/TooTallNate/Java-WebSocket/security/advisories/GHSA-gw55-jm4h-x339)

#### P2-04 · Redact session and signaling diagnostics by default

- **Affected** `C/RtaWebsocketClient.java` (`onMessage`), `C/SessionManager.java` (`updateNonces`, `dumpSession`), `C/SessionManagerCore.java` (`publishSession`, `updateSessionInternal`, `checkPrivacySettings`), relay and webhook companion log sites.
- **Problem and impact** Debug output includes full RTA frames and per-player nonce values. Session error handling logs raw bodies at normal levels, and a dump can include membership, identifiers and session data that an operator may paste into support channels. Relay offers include SDP details. This review did not inspect real credentials or runtime logs.
- **Fix** Redact credential and join material at the diagnostic boundaries, retain operation/status/cause and useful scope, and make explicitly requested dumps clearly identified and safe to share by default. Retain command names and filenames. PATCH-04 owns notification failures and PATCH-05 owns relay payload logging. PATCH-06 owns Xbox session/RTA diagnostics and dumps.
- **Dependencies / related / risk / validation / owner** TEST-01, PATCH-04–05 / P1-07, P1-13 / medium, operator diagnostics / CP3 synthetic marker redaction and usable support output / **PATCH-06**.

#### P2-05 · Preserve administrator data during config migrations

- **Affected** `C/configs/ConfigLoader.java` (`loadConfig`, versioned transformations, `ExcludePlatform` processor).
- **Problem and impact** On a version change the loader deserializes then writes an entirely fresh root to keep ordering. Unknown keys and existing comments are lost even where a migration does not target them. Its current override order correctly avoids persisting JVM endpoint options.
- **Fix** Preserve the migrated source tree and retained operator notes while applying defaults and platform exclusions only where intended. Keep the transformation versions and intentional old-key removals. Validate effective endpoint overrides separately from the persisted document.
- **Dependencies / related / risk / validation / owner** TEST-01 / P1-05 / medium, legacy cases / CP4 version 2/7/8/9 and new/empty config, comments and unknown keys, JVM overrides / **PATCH-07**.

### P3 · Cleanup and polish

#### P3-01 · Remove unreferenced catalog entries and outdated guidance

- **Affected** `gradle/libs.versions.toml` (`configurate-core` alias and version), `C/models/ws/MessageType.java` (commented enum), `C/configs/CoreConfig.java` (`FriendSyncConfig.updateInterval` comment), `README.md` (Standalone installation).
- **Problem and impact** No tracked build logic references the catalog alias. Actual Configurate dependency remains transitive through the interface/YAML modules. The enum has an obsolete commented duplicate, and the friend-sync setting and Standalone startup instructions describe the wrong operation or product.
- **Fix** Remove the alias and its unused version key, remove the commented enum and fix both descriptions. Check Gradle catalog consumers and preserve enum values and Configurate resolution. Avoid changing wire fields or public API.
- **Dependencies / related / risk / validation / owner** PATCH-06, PATCH-07, PATCH-11 for overlapping files / no functional dependency / low / CP6 search references, inspect dependency resolution and build / **PATCH-12**.

## 3. Quick Wins

PATCH-12 batches P3-01 only. Remove the unreferenced Configurate catalog alias/version and outdated enum comment, then correct the friend interval and Standalone installation descriptions. One reference scan, resolved Configurate graph comparison and build cover the batch. Function-specific cleanup travels with the owning patch in §4.

## 4. Redundancy Removal & Code Cleanup

### Confirmed and scheduled

Paths use the exact package roots defined in §1. All rows explicitly appear in the owning prompt as a deletion or simplification. The owner validates the surrounding behavior before removing its old path.

| Path and symbol | Removal or simplification and benefit | Finding → patch | Verification before removal and after replacement |
|---|---|---|---|
| `C/storage/FileStorageManager.java` `write`, `cleanup` | Replace direct JSON overwrite and blanket preorder `File.delete` with one safe write path and ownership-aware cleanup. Fewer partial states and reported failures. | P0-01, P1-01 → PATCH-01 | Check main/child call sites and current filenames. Confirm legacy accounts work and unrelated files survive. |
| `C/GalleryManager.java` `setShowcase`, `deleteImage`; `C/SessionManagerCore.java` `createSession` | Remove the delete-every-other-image loop and now-unused delete helper if safe ownership-based retirement is unnecessary. Remove showcase calls from repeated session creation and exhaustive rereads where verified. Reduce destructive I/O and reconnect time. | P0-02, P2-01 → PATCH-02 | Inspect featured behavior, retained media and image idempotence. Compare list/download requests. |
| `C/AuthManager.java` `initialise`, `getManager`; `C/SessionManagerCore.java` `init` | Remove duplicate immediate token refresh and the unused `BedrockAuthManager manager` local. Install cache/device listeners once and preserve auth call side effects. | P1-02 → PATCH-04 | Count auth calls and callback registrations with migrated and cached data. |
| `C/notifications/SlackNotificationManager.java` `sendNotification` | Delete hand-built JSON and per-send client construction. One checked serialization and bounded HTTP path. | P1-11 → PATCH-04 | Validate Slack-format JSON, default/custom templates and disabled behavior. |
| `C/SessionManagerCore.java` `recoveryRetry`, `rtaRenewal`, `refreshSession`; `C/nethernet/HttpRelaySignaling.java` `flush`, `close` | Retire overlapping lifecycle schedules when the single owner is in place. Remove raw SDP debug output and duplicate terminal cleanup. Retain the health poll and logs identifying the event. | P1-06, P1-13 → PATCH-05 | Time-based lifecycle tests, sanitized diagnostics, and packaged idle/in-flight teardown. |
| `C/SessionManager.java` `rotateSession`, `onSessionCreated`, `updateNonces`; `C/RtaWebsocketClient.java` `onMessage` | Consolidate duplicate sub-account republishing behind a confirmed parent publication and remove raw nonce/frame dumps. | P1-07, P1-14, P2-04 → PATCH-06 | Test success, partial rejoin, restart and unchanged membership after failed write. Verify redacted dumps. |
| `G/MCXboxBroadcastExtension.java` and `S/StandaloneMain.java` duplicated MOTD fallback and port parsing; `C/configs/ConfigLoader.java` fresh-root migration write | Remove early duplicate gamertag fallbacks, consolidate configured port parsing, and persist the migrated tree directly when compatible with platform defaults/exclusions. | P1-04, P1-05, P2-05 → PATCH-07 | Both launchers, normal and blank server details, legacy migration fixtures, no persisted JVM overrides. |
| `C/SessionManager.java` `pendingSubSessions`, `subSessionManagers`, retry/removal/shutdown | Replace independently scheduled, ID-only transitions with one ownership decision per account. Keep existing status semantics and cancellation. | P1-08 → PATCH-08 | Race tests and remove/re-add with a late old login and in-flight task. |
| `C/FriendManager.java` `toAdd`, `toRemove`, `callInternalProcess` | Collapse competing intents and drain submission paths under one account owner. Remove in-place shared list edits. | P1-09 → PATCH-09 | Retry, active command, guest filter and friend-cache consistency tests. |
| `C/FriendManager.java` remove success history clear; `C/SessionManager.java` `expireFriends`; `C/storage/FileStorageManager.java` SQLite statements | Move shared history clearing to the component that can verify complete removal. Eliminate repeat observations of the same XUID in a sweep. Replace duplicate string-built statements with bound queries. | P1-10, P2-02 → PATCH-10 | Temporary SQLite persistence and statement counts. Check manual unfriend/re-add and partial expiry/restart. |
| `build-logic/src/main/kotlin/geyserversions.kt` `GeyserMinecraftVersion.obtain`, Modrinth convention | Remove the fixed compatibility fallback. If version metadata comes from verified build inputs, remove the redundant raw-catalog fetch and unused value source. | P1-12 → PATCH-11 | Verify the selected Geyser build's supported Minecraft Java version and exercise release with networking disabled. |
| `gradle/libs.versions.toml` `libraries.configurate-core`, `versions.configurate-core`; `C/models/ws/MessageType.java` commented enum; `C/configs/CoreConfig.java` `FriendSyncConfig.updateInterval`; `README.md` Standalone step 3 | Remove two unused catalog entries and the commented enum, correct two descriptions. Shrinks misleading config and maintenance surface. | P3-01 → PATCH-12 | Tracked build-reference scan, dependency graph comparison, Gradle build. |

### Suspected or deferred candidates

| Path and symbol | Evidence, prerequisite and disposition |
|---|---|
| `C/AuthManager.java#getPlayfabSessionTicket`, `C/Logger.java#getStackTrace`, `C/SessionInfo.java#copy`, `C/notifications/EmptyNotificationManager.java`, the no-argument dump getters in `C/storage/StorageManager.java`, and `C/ExpandedSessionInfo.java` `rakNetGUID` accessors, device ID and their backing fields | No tracked internal consumer found for these entry points. The JAR exposes them and a separate Manager consumes the core. Defer deletion until downstream usage and intended compatibility are established. Keep the `rakNetGUID` wire field in `C/models/session/SessionCustomProperties.java` independent of the Java accessor question. Public/protected seams in `SessionManagerCore` carry the same check. |
| `C/models/friend/PeopleResponse.java`, `C/models/friend/FriendStatusResponse.java`, `C/models/session/CreateSessionResponse.java`, `C/DateConverter.java`, `C/InstantConverter.java` | Several response fields are unread by current callers, but types are public and Gson reflects them. Defer DTO pruning unless compatibility is verified and response parsing is measured as a material cost. Preserve date adapters and wire casing. |
| `C/configs/ConfigLoader.java` empty version steps and `ExcludePlatform`; `C/SessionInfo.java` count adjustments; `C/configs/CoreConfig.java` `configFallback`, `hideOldSessions`, `allowIpv6` | Existing migration, configuration and Bedrock compatibility contracts. Keep and test relevant behavior. Optional fallback serves configured deployments. Only reconsider count coercion with evidence from supported Bedrock clients. |
| `C/SessionManager.java` periodic `writeSession` and `C/SessionManagerCore.java` presence heartbeat | There is possible egress reduction for unchanged publications, but periodic updates have recovery and service-liveness semantics. Keep until service behavior and a measured run show they can safely be suppressed. CP3 supplies the baseline. |
| `bootstrap/standalone/Dockerfile` JDK image, `libstdc++6`, `/tmp` permissions; `build-logic/src/main/kotlin/com.rtm516.mcxboxbroadcast.shadow-conventions.gradle.kts` native exclusions; `core/build.gradle.kts` dependency scopes and shared Maven publication convention | Linux native loading, JLine and external consumers can depend on these. PATCH-11 verifies packaging and dependency ownership. Defer native/DSL size-only cleanup and Docker base changes until the supported build and container matrix supplies evidence. The broad `/tmp` permission change warrants deployment-isolation review before altering native extraction behavior. |
| `C/SessionManagerCore.java` 5 s friendship wait; `C/SessionManager.java` separate login executor; `C/FriendManager.java` legacy People service handling | Wait is a coarse synchronization point, and login executor isolates blocking device auth. PATCH-08 controls their lifecycle and concurrency. Preserve the wait where necessary until the Xbox service supplies a dependable friendship-ready signal. Preserve the known terminal friend codes and guest exclusion. |

## 5. Shared Testing Infrastructure & Reusable Test Harnesses

CI runs `./gradlew build` with standard Java source sets and uploads both shaded artifacts. There is no tracked test dependency or suite. The ignored `.gradle/rta-probe` uses an instrumented lifecycle probe and `.gradle/split-prs/probes` contains JUnit fixtures for recovery, Retry-After, endpoints, shutdown, packaging, MOTD and timeouts. They are optional source material, with assumptions tied to their original branches. No test should require those directories, a real account, a prior chat, or a downloaded binary fixture with an undocumented origin.

**TEST-01** establishes JUnit Jupiter on the existing Gradle test tasks and puts the first tests under `core/src/test/java`. Reuse JUnit temporary directories for files and SQLite. Use JDK loopback HTTP or small fixture responses for destination/status tests. Extract a scheduler or HTTP response helper only after a second case needs it. Place shared test helpers under the relevant module's `src/test/java` and keep packaged-JAR assertions with the owning bootstrap dependency. Port the smallest relevant parts of local probes as their patches land. Beneficiaries are PATCH-01–11, especially the persistence, gallery, lifecycle, transport and queue tests. Validate that at least one real test runs under `build`, existing CI needs no added service, and an isolated fixture can finish without polling sleeps or credentials.

**TEST-02** is the final run across shipped artifacts and live deployments when available. It reuses tracked tests and CP1–6 baselines. Keep startup, Geyser host packaging, SQLite, all credentials, and client validation within the actual entry points. Detailed gates are in §8.

## 6. Dependency Analysis & Patch Grouping

- TEST-01 is a small prerequisite for the two critical patches and directly supplies their fixture runner. If a release is imminent, apply the containment and deletion fixes first with the same scoped assertions, then fold them into the JUnit runner without rewriting the test logic. PATCH-01 and PATCH-02 can proceed together. PATCH-03 is independent of both and can run while one is awaiting review.
- Apply gallery isolation and auth ownership before touching recovery. PATCH-05 owns sockets, deadlines, transport callbacks and relay disposal. PATCH-06 owns response validation and the published reference, nonce and rollover semantics. Verify the runtime conditions behind the fork recovery branch before reusing its changes. Merge #430's relevant relay teardown into PATCH-05. PATCH-08 owns pending-login cleanup and cancellation. PATCH-07 owns Geyser shutdown integration and #426's operator-facing timeout log, after PATCH-05 preserves the cause.
- PATCH-07 integrates #427 and #428 at entry points that already need single-generation state and config validation. Recheck effective ports on the supported Geyser build. PATCH-08–10 then work through the account lifecycle, friend queue and shared expiry ownership in that order. Keep cache commit/cleanup boundaries from PATCH-01 and transport/DB shutdown boundaries from PATCH-05 and PATCH-07.
- PATCH-11 can start after PATCH-03 on an isolated branch. Coordinate catalog and build-logic changes across the two packaging patches, then validate publication with combined artifacts once. PATCH-12 follows the patches that touch its files. TEST-02 consumes the full integrated state without requiring another review pass.
- The baseline already includes #413's renewal changes. At the dated status check #424, #426, #427, #428, #430 and the fork recovery PR were open and unmerged. Each relevant prompt calls out the overlapped changes and verification. Local history provides implementation candidates if remote state moves. Source and artifact requirements decide what remains to integrate.

## 7. Preferred Implementation Run Order

Patch numbers reflect the order below. `Parallel` denotes files that can be worked on independently in isolated checkouts. Platform smoke and client gates are described in §8. The model names and levels below match the available Codex model settings. Each prompt defaults to one implementing agent and embeds its own scope and completion instructions.

| Run Order | Patch ID | Patch Title | Included Finding IDs | Prerequisites | Complexity | Regression Risk | Recommended Model | Reasoning Effort | Execution Mode |
|---:|---|---|---|---|---|---|---|---|---|
| 1 | TEST-01 | Establish the Gradle test baseline | Shared testing | None | Low | Low | GPT6.2 Sol | Medium | First, CP0 |
| 2 | PATCH-01 | Protect sub-account files and persistence | P0-01, P1-01 | TEST-01 | Medium | Medium | GPT6.2 Sol | High | Parallel with PATCH-02/03, CP1 |
| 3 | PATCH-02 | Preserve media and bound showcase sync | P0-02, P2-01 | TEST-01 | Medium | Medium | GPT6.2 Sol | Medium | Parallel with PATCH-01/03, CP1 |
| 4 | PATCH-03 | Isolate Geyser authentication packaging | P1-03 | TEST-01 | Medium | Medium | GPT6.2 Sol | Medium | Parallel with PATCH-01/02, CP2 |
| 5 | PATCH-04 | Stabilize authentication and notifications | P1-02, P1-11 | TEST-01, PATCH-01, PATCH-03 for packaged validation | High | High | GPT6.2 Sol | High | Sequential, CP2 |
| 6 | PATCH-05 | Coordinate RTA and signaling recovery | P1-06, P1-13 | TEST-01, PATCH-02, PATCH-04 | High | High | GPT6.2 Sol | High | Sequential, CP3 |
| 7 | PATCH-06 | Validate Xbox responses and commit consistent session state | P1-07, P1-14, P2-04 | TEST-01, PATCH-05 | High | High | GPT6.2 Sol | High | Sequential, CP3 |
| 8 | PATCH-07 | Fix bootstrap lifecycle, endpoints and migration | P1-04, P1-05, P2-05 | TEST-01, PATCH-04–06 | High | High | GPT6.2 Sol | High | Sequential, CP4 |
| 9 | PATCH-08 | Own sub-account operations by generation | P1-08 | TEST-01, PATCH-01, PATCH-04–07 | High | High | GPT6.2 Sol | High | Sequential, CP5 |
| 10 | PATCH-09 | Serialize friend operations and backoff | P1-09 | TEST-01, PATCH-08 | Medium | High | GPT6.2 Sol | High | Sequential, CP5 |
| 11 | PATCH-10 | Keep expiry and SQLite history consistent | P1-10, P2-02 | TEST-01, PATCH-07–09 | High | High | GPT6.2 Sol | High | Sequential, CP5 |
| 12 | PATCH-11 | Harden release, build and dependency inputs | P1-12, P2-03 | TEST-01, PATCH-03 | Medium | Medium | GPT6.2 Sol | High | Parallel with PATCH-04–10, CP6 after integration |
| 13 | PATCH-12 | Remove catalog and documentation leftovers | P3-01 | PATCH-06, PATCH-07, PATCH-11 for overlapping files | Low | Low | GPT6.2 Sol | Low | Sequential, CP6 |
| 14 | TEST-02 | Run integrated release-candidate validation | All affected behaviors | PATCH-01–12 | Medium | Medium | GPT6.2 Sol | Medium | Final automated and manual gate, CP7 |

### 1. TEST-01 — Establish the Gradle test baseline

**Scope and grouping** `core/build.gradle.kts`, the version catalog or Java conventions only as needed, and standard test sources. One test platform gives every subsequent patch a CI entry point. **Prerequisite and validation** Existing Gradle wrapper and Java 17/21 setup, CP0.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Wiring Gradle discovery and choosing small reusable fixtures require checking the existing build conventions.

```text
In MCXboxBroadcast, add minimal tracked JUnit Jupiter support to the existing Gradle test tasks, starting in :core. Inspect settings.gradle.kts, core/build.gradle.kts, gradle/libs.versions.toml and build-logic Java conventions first. Verify the current build and whether tests already exist. Keep existing CI's build entry point. Use standard test source sets, JUnit temporary directories for isolated files, and small local fixtures. Add a representative passing test for an existing stable behavior, such as SessionInfo normalization, to prove execution. If .gradle/rta-probe or .gradle/split-prs/probes exists, use it as optional reference. Tracked tests must run from a fresh checkout. Defer shared helper extraction until it has multiple users. Preserve production code and packaging. Run :core:test, build and git diff --check, and verify the test appears in Gradle's results. Default to one agent. Report up to 100–200 words under Changed Files & Improvements, Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable. Give one line per changed file/group and omit diffs and full logs.
```

### 2. PATCH-01 — Protect sub-account files and persistence

**Scope and grouping** `FileStorageManager`, `StorageManager` if necessary, and `SessionManager` list/durable remove paths. They form one filesystem and persistence boundary. **Prerequisite and validation** Tracked JUnit, temporary-directory and failing-storage tests, CP1.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Safe path resolution and failure ordering must preserve existing accounts and primary data.

```text
In MCXboxBroadcast, verify :core JUnit runs and inspect FileStorageManager.subSession/cleanup/write, StorageManager, and SessionManager.startSubSession/savedSubSessions/updateSavedSubSessions/removeSubSession/deleteSubSessionCache. Sub-account IDs from both admin command surfaces and the saved JSON list can reach destructive file operations without a storage boundary. Validate IDs on entry/loading and enforce an account-owned path in storage, including platform aliases and link/reparse handling. Preserve valid existing account paths. Restrict deletion to owned artifacts, surface failures, and remove empty account directories safely. Replace direct JSON writes with same-directory atomic replacement where supported and preserve prior files on failure. Distinguish an absent list from a failed or invalid read, including JSON null. Propagate save failure so removal success and cache deletion follow durable ID removal. Keep old filenames and intentional auth-cache clearing semantics. Scope this patch to filesystem and persistence; keep login scheduling behavior. Use isolated temp fixtures to assert valid legacy accounts work, invalid references are rejected, unrelated sentinel files survive, a failed replacement preserves prior bytes and storage failures never report successful removal. Run :core:test, build and git diff --check. Default to one agent. Report Changed Files & Improvements with one line per file/group, Validation with tests/build PASS, FAIL or NOT RUN and details, and Skipped, Failed, or Deviated if applicable. Use at most 100–200 words and omit diffs and full logs.
```

### 3. PATCH-02 — Preserve media and bound showcase sync

**Scope and grouping** `GalleryManager`, image models if necessary, the showcase call in `SessionManagerCore`, and the Custom Image docs. Combine deletion safety and I/O because both depend on the same service results. **Prerequisite and validation** Tracked JUnit, a scripted loopback or fake HTTP fixture, CP1.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** This is one optional integration with testable media and request boundaries.

```text
In MCXboxBroadcast with :core JUnit enabled, inspect GalleryManager.setShowcase/getImages/getImage/getImageHash/uploadImage/deleteImage and the call in SessionManagerCore.createSession. Remove the bulk delete loop and remove deleteImage if no verified Broadcaster-owned retirement is required. Keep the screenshot.jpg feature and featured-item behavior. Verify the gallery contract before selecting a separate feature operation or assuming upload flags and image URLs. Preserve other media on match, upload, partial failure and unsupported responses. Make optional sync independent of session readiness and repeated recovery, with bounded fetch/decode and retries. Avoid rereading unchanged images where verified metadata or scoped state can establish identity. Compare supported image types without a DataBufferByte assumption. Send Minecraft credentials only to approved HTTPS destinations and control redirects, after checking the service/CDN contract. Update the Custom Image documentation to state the actual outcome. Reuse small JUnit fixtures for a multi-image gallery, invalid image/response, failed update, credential destination policy, and ordinary repeat sync request counts. Verify an image failure still permits the broadcast. Run :core:test, build and git diff --check. Default to one agent. Report Changed Files & Improvements, Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable. Use one line per file/group and at most 100–200 words, with no diffs or full logs.
```

### 4. PATCH-03 — Isolate Geyser authentication packaging

**Scope and grouping** Extension Shadow configuration, local auth HTTP factory or equivalent, decoder dependencies and license resources. They must ship together to verify classloader behavior. **Prerequisite and validation** Tracked JUnit, real Shadow JAR and optional prior probes, CP2.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** The existing combined branch and narrowly scoped packaged checks bound the work.

```text
In MCXboxBroadcast, verify the tracked Gradle test setup and inspect bootstrap/geyser/build.gradle.kts for MinecraftAuth and Commons HTTP class relocation. Compare upstream PR #424 (https://github.com/MCXboxBroadcast/Broadcaster/pull/424) or local codex/geyser-auth-reactor at 200a910. The extension must select the JDK HTTP executor without touching optional host transports, and decode advertised Brotli and Zstandard responses from compatible bundled dependencies. Adapt only missing behavior. Retain auth HTTP settings and include required license/notice files. Preserve standalone behavior and the Geyser compile-only dependency boundary. Port relevant optional .gradle/split-prs/probes/codecs and .gradle/reactor-classloader-probe assertions to tracked artifact tests where practical, making them reproducible without local caches beyond Gradle dependencies. Verify expected class ownership, no optional transport probes, decoder fixtures, and normal supported encodings. Run the extension artifact check, build both Shadow JARs, inspect their entries and run git diff --check. Record live Geyser cached and device-code smoke status separately. Default to one agent. Report Changed Files & Improvements, Validation with PASS, FAIL or NOT RUN and details, and Skipped, Failed, or Deviated if applicable. Use one line per file/group, at most 100–200 words, and omit diffs and full logs.
```

### 5. PATCH-04 — Stabilize authentication and notifications

**Scope and grouping** `AuthManager`, auth-facing `SessionManagerCore` paths, webhook managers and template documentation. Device-code notification is a failure boundary within login. **Prerequisite and validation** Atomic file storage and extension HTTP packaging, CP2.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** In-flight auth, cache migration, refresh callbacks and stop behavior have to agree.

```text
In MCXboxBroadcast, verify FileStorageManager already preserves prior JSON on failed commits, JUnit runs, and Geyser auth packaging is available for combined smoke tests. Inspect AuthManager.initialise/getManager/refreshTokens/saveToCache/device listeners, SessionManagerCore.init and token accessors, and BaseNotificationManager/SlackNotificationManager. Make per-account initialization single-owner and expose readiness only after auth succeeds. Propagate typed cancellation, age-verification and authentication failures with causes. Keep v4 migration, a single invalid-grant re-login and existing persisted data on transient errors. Remove duplicate immediate refresh and the unused BedrockAuthManager local in SessionManagerCore.init while preserving the auth call. Request the credential actually needed and register one cache/device listener per generation. For webhooks, gate template formatting on enabled state, replace manual JSON with Gson and per-send HTTP client construction with one bounded client, handle bad format/URI, deadlines, HTTP status and interruption so notifications cannot derail auth or friend operations. Redact device codes and webhook credentials from webhook failure diagnostics and retain private local sign-in instructions. Preserve Slack/Discord compatible templates and document device-code forwarding sensitivity. Cover cached, migrated and initial auth, cancellation, duplicate calls/listeners, transient failure, JSON encoding and disabled/broken webhooks with JUnit fixtures. Run :core:test, build both artifacts and git diff --check. Default to one agent. Report Changed Files & Improvements, Validation with PASS, FAIL or NOT RUN and relevant details, and Skipped, Failed, or Deviated if applicable, in 100–200 words or fewer without full logs or diffs.
```

### 6. PATCH-05 — Coordinate RTA and signaling recovery

**Scope and grouping** `SessionManagerCore`, `RtaWebsocketClient`, `HttpRelaySignaling`, related checked exceptions and the connected session caller. A single owner is needed for watchdog, callbacks, backoff and resource disposal. **Prerequisite and validation** Independent gallery sync, stable auth callback, tracked JUnit and optional local lifecycle probes, CP3.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Transport replacement, rate limits and renewal ordering are coupled and benefit from deterministic lifecycle tests.

```text
In MCXboxBroadcast, verify standalone/gallery publication is independent of optional screenshot I/O, auth emits one callback per device refresh, and :core JUnit runs. Inspect SessionManagerCore.checkConnection/refreshSession/recoverSession/renewRtaWebsocket/setupNetherNet, RtaWebsocketClient, HttpRelaySignaling.flush/close/PendingOffer and session exceptions. Compare fork PR https://github.com/Crosis47/Broadcaster/pull/1 or local codex/nethernet-signaling-recovery at 542b636 and the relay portion of https://github.com/MCXboxBroadcast/Broadcaster/pull/430. Reuse verified pieces with a single lifecycle owner replacing competing timers. On a terminal signaling loss or watchdog miss, create a fresh transport, wait for readiness and update SupportedConnections only if needed. Keep healthy RTA and its original 90-minute monotonic deadline. Use full recreation when targeted recovery fails or another connection is unhealthy. Respect bounded jittered backoff and Retry-After through ready/publish paths, preserve interruption and timeout causes, and guard stale callbacks and shutdown. Bound each negotiation to its sender and connection, retain quiet/max candidate timing and IPv6 policy, track active HTTP work and dispose exactly once on finish, failure, cancellation and close without eager classloading on idle shutdown. Remove raw SDP payload logging and duplicate terminal cleanup. Keep publication semantics and sub-account generation changes scoped for follow-up. Port relevant deterministic cases if .gradle/split-prs/probes/nethernet or .gradle/rta-probe is present. Assert RTA renewal/rollback, one recovery on overlapping events, preserved RTA deadline, cooldown, and zero work after close using offline scheduling and normal relay fixtures. Run both artifacts, focused tests, build and git diff --check. Default to one agent. Report up to 100–200 words under Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated when applicable. Omit full logs/diffs.
```

### 7. PATCH-06 — Validate Xbox responses and commit consistent session state

**Scope and grouping** Xbox session response, RTA frame parsing, presence and social summary, publication and diagnostics across `SessionManagerCore`, `SessionManager`, `SubSessionManager`, `RtaWebsocketClient` and relevant models. Confirmed responses govern all publication transitions. **Prerequisite and validation** Tracked JUnit and a recovery owner preserving retry metadata, CP3.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** MPSD and sub-account visibility require handling partial success across several calls.

```text
In MCXboxBroadcast, verify tracked JUnit and that SessionManagerCore already coordinates recovery/renewal and preserves status, timeout and cooldown information. Inspect publishSession, writeSession, updateNonces, checkMemberCount, rotateSession, onSessionCreated, SubSessionManager.writeSession/getSessionId, RtaWebsocketClient.onMessage, socialSummary/listSessions and updatePresence. Validate status, then required response fields before changing state. Handle missing or partial handles/membership, unknown or malformed frame types and failed subscription status. Use null-safe shape checks and retain valid current state. Report unavailable friend counts, keep heartbeat delays positive and bounded, and distinguish presence failure from success. Keep nonce changes dirty until a confirmed MPSD update so the same roster retries the write. Stage replacement session ID/handle/nonces through a confirmed transition, preserve the previous usable reference on failure where possible, and explicitly reconcile partial remote success. Give each sub-account one coherent parent reference and consolidate duplicated rejoin code with bounded, rate-aware retry for failed memberships. Preserve 28-member rollover and the 30-second join grace, and keep RTA-only renewal and health monitoring. Remove raw Xbox frame, nonce and error-body logging, and redact private fields in dumps while retaining the command, filenames and actionable diagnostics. Exercise fake responses for valid and failed writes, unchanged roster after failure, malformed/unknown frames, presence failures, partial rotation, grace and sub-account rejoin. Verify synthetic sensitive markers stay out of shareable output. Run :core:test, build and git diff --check. Default to one agent. Summarize Changed Files & Improvements one line per file/group, Validation (tests/build PASS, FAIL or NOT RUN and details), and Skipped, Failed, or Deviated if applicable. Keep under 100–200 words, without full logs or diffs.
```

### 8. PATCH-07 — Fix bootstrap lifecycle, endpoints and migration

**Scope and grouping** Both launchers, console parser, `ConfigLoader`, `CoreConfig`, `SessionInfo`/`ExpandedSessionInfo`, `PingUtil` and endpoint diagnostic call sites. Port and metadata resolution happen during the startup generation. **Prerequisite and validation** Typed auth state and cause-preserving lifecycle, tracked JUnit, CP4.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Both startup paths must agree on configuration precedence, ownership and shutdown while keeping platform integration intact.

```text
In MCXboxBroadcast, verify auth readiness is typed, lone recovery ownership and timeout causes are available, and publication uses consistent session snapshots. Inspect MCXboxBroadcastExtension.onPostInitialize/onBedrockPing/createSession/restart/tick/onShutdown, StandaloneMain.main/restart/createSession/updateSessionInfo, StandaloneLoggerImpl.runCommand, ConfigLoader, CoreConfig, expanded server details and PingUtil. Compare upstream PR #427 (https://github.com/MCXboxBroadcast/Broadcaster/pull/427), #428 (https://github.com/MCXboxBroadcast/Broadcaster/pull/428), and the Geyser logging/shutdown call sites of #426/#430, or their local sibling branches. Reuse changes already present. Bind startup/ticks/stop to their own manager generation, close replaced or partially launched instances, and publish one consistent ping snapshot. Set the blank host-name fallback after successful auth and remove early copies. Keep last live details when fallback is disabled and configured data when enabled. Preserve cancel/stop and add Standalone JVM shutdown cleanup. Make both console surfaces safe before readiness, handle missing arguments with usage, and retain commands and Geyser console-only protection. Share configured port validation across launchers, preserve JVM override precedence, use the actual Geyser TCP signaling port in auto mode and distinguish status unavailable from unreachable signaling. Keep operator config comments and unowned keys during migration, preserve intentional old-key transforms and platform exclusions, and keep JVM overrides out of saved configs. Log transient Geyser update timeouts concisely. Add fixture coverage for old/current config, endpoint cases, blank/partial state, restart and stop. Reuse loopback endpoint probes if present. Run targeted tests, both builds and git diff --check, then report live Geyser and Standalone startup/stop results separately. Default to one agent. Summarize Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable, in 100–200 words or fewer, without full logs or diffs.
```

### 9. PATCH-08 — Own sub-account operations by generation

**Scope and grouping** Account maps, login/retry/removal, per-account presence/friend scheduling and teardown. Account attempts and their async side effects share a cancellation boundary. **Prerequisite and validation** Safe durable filesystem state, auth and bootstrap/session generation behavior, CP5.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Correctness depends on ownership through cancellation, saved state and late completion.

```text
In MCXboxBroadcast, verify the storage boundary and atomic saved IDs, explicit auth readiness, consistent published parent reference and launcher restart/stop behavior. Inspect SessionManager.startSubSession/scheduleSubSessionRetry/removeSubSession/shutdown, SubSessionManager, SessionManagerCore presence scheduling and FriendManager.initAutoFriend/internal job entry. Replace ID-only check/put/remove transitions with an atomic reservation and per-attempt identity. Ensure visibility requires an initialized child and any required durable save. Serialize persistence transitions without opposite lock ordering, bound blocking login concurrency, and preserve saved account re-login and normal console UX. Shutdown and remove must cancel an account's presence, friend poll/mutation, retry and login work without shutting down the shared executor for live accounts. Stale work must not promote, remove or clean a newer account. Retain cleanup of genuinely abandoned new caches, and reuse the same cleanup path for init failure and stop. Incorporate just the pending-login cleanup from upstream #430 if useful. Use tracked JUnit with controlled completion/barriers and existing executor substitutes to assert duplicate add, remove/re-add with old completion, saved retry/removal, cancelled login and idle/in-flight shutdown. Preserve friend retry policy for its own focused change. Run tests, both builds and git diff --check. Default to one agent. Summarize Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable in at most 100–200 words. Give one line per file/group and omit full logs/diffs.
```

### 10. PATCH-09 — Serialize friend operations and backoff

**Scope and grouping** `FriendManager`, relevant People response handling and retry helper reuse. One scheduler owner governs intent, status and cache. **Prerequisite and validation** Per-account cancellable task ownership and tracked JUnit, CP5.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** New intents must survive old in-flight results, transient failures and account shutdown.

```text
In MCXboxBroadcast, verify child accounts and their friend tasks already have cancellable generation ownership and JUnit runs. Inspect FriendManager.get/add/addIfRequired/remove/callInternalProcess/internalProcess/acceptPendingFriendRequests/lastFriendCache and People DTOs. Consolidate competing toAdd/toRemove mutations into one current intent per XUID and run one serialized drain. Coalesce polling and RTA triggers. Commit only valid success responses and a stable cache snapshot; propagate unavailable reads instead of publishing empty authority. A late result must leave a newer intent intact. Reuse Retry-After parsing where compatible, support delay/date/missing headers, and bound transient retries. Distinguish permanent errors and preserve the known People terminal outcomes, guest exclusion, restriction notification and initial invite. Keep independent add/remove limits where the contract or test proves it and preserve child cancellation. Replace shared in-place list edits and duplicate drain scheduling. Avoid pruning public DTO fields. Add deterministic mock or loopback cases for concurrent triggers, failed reads, reversed intents, permanent errors, repeated 429, expiry-initiated removal, terminal outcomes and stop. Leave shared-history completion policy to expiry work. Run :core:test, build and git diff --check. Default to one agent. Report Changed Files & Improvements, Validation with PASS, FAIL or NOT RUN and details, and Skipped, Failed, or Deviated if applicable in up to 100–200 words, with no full logs/diffs.
```

### 11. PATCH-10 — Keep expiry and SQLite history consistent

**Scope and grouping** Expiry coordination, hook points in the friend drain, relay activity and root SQLite ownership. They share timestamp meaning and lifetime. **Prerequisite and validation** Launcher lifecycle, sub-account state and friend intent outcomes, CP5.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Partial cross-account removal and shared history must survive restart while live activity can still supersede expiry.

```text
In MCXboxBroadcast, verify launcher generations close, the sub-account registry tracks desired/saved accounts across retries, and FriendManager reports serialized mutation outcomes and supports owned cancellation. Inspect SessionManager.expireFriends, FriendManager history writes and removal, HttpRelaySignaling.recordJoin, StorageManager and FileStorageManager.SqlitePlayerHistoryStorage. Keep history across partial expiry removals and restart, protect all managed accounts including saved accounts pending retry, and allow newer activity to supersede queued expiry before a destructive request is sent. Move global clear out of per-account success; clear only when the group outcome is known and preserve intentional re-add/manual removal semantics. Document validated relay as the standalone activity signal. Use prepared statements for each XUID query, close JDBC resources, coordinate shared access and close the real root database exactly once after owned work drains. Child close must leave the shared history usable. Preserve schema, filenames and existing rows. Measure statement counts and duration on a representative multi-account fixture before changing queries. Deduplicate per-XUID observations per sweep, and batch only if measured results justify it. Add real temporary SQLite and controlled queue tests for partial removal/restart, inactive managed accounts, fresh activity just before expiry, manual operations, repeated close and existing DB reads. Run targeted tests, build and git diff --check. Default to one agent. Summarize Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with relevant details), and Skipped, Failed, or Deviated when applicable in at most 100–200 words. Omit diffs/full logs.
```

### 12. PATCH-11 — Harden release, build and dependency inputs

**Scope and grouping** Gradle dependency inputs and toolchains, shipped runtime verification, release workflows, Modrinth metadata and the panel egg. Build provenance and publication both depend on known artifact inputs. **Prerequisite and validation** Integrated Geyser auth packaging, CI build baseline, no-publication dry-run fixtures, CP6.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** Release recovery, dependency ownership and native/runtime compatibility must be validated together.

```text
In MCXboxBroadcast, verify the Gradle tests and Geyser artifact's HTTP isolation and decoders. Inspect .github/workflows/release.yml, manager.yml for compatibility, the Modrinth convention, geyserversions.kt, wrapper properties, Java conventions, version catalog, both shaded JARs and egg-m-c-xbox-broadcast.json. Serialize master release runs, validate version/tag calculation and support a predictable same-version retry after a partial publish. Report Modrinth failures. Remove the hardcoded compatibility fallback and remove the raw-catalog fetch/value source if the build already has authoritative Geyser compatibility metadata. Preserve artifact names and channels. In the egg, validate the filename, require a successful download and replace only after an artifact check. Check runtime graphs and actual shipped/host-owned libraries against primary advisories, especially the bundled Netty 4.1.130.Final HttpClientCodec on Xbox signaling (GHSA-57rv-r2g8-2cj3), standalone versus host Netty, Log4j 2.20.0 with stock PatternLayout, JLine 3.23.0 (GHSA-5q95-hrpc-m3w3), SQLite and auth transport. Prioritize reachable advisories and verify compatible updates without blanket transitive forcing. Review the container's /tmp behavior alongside native extraction tests before considering a change. Make mavenLocal opt-in, pin wrapper verification, constrain mutable inputs where supported, and enforce the expected Java API targets. Validate Android/other native exclusions only for supported platforms. Run both builds, tests and git diff --check, inspect runtime dependency insight and packaged artifact ownership, lint workflows and exercise offline failed-install/partial-release fixtures. Do not publish, push a tag or invoke external dispatch during validation. Default to one agent. Report Changed Files & Improvements, Validation (PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable in 100–200 words or fewer, without full logs or diffs.
```

### 13. PATCH-12 — Remove catalog and documentation leftovers

**Scope and grouping** Catalog declarations, one stale enum comment, one config comment and one README line. One build covers the batch. **Prerequisite and validation** Integrated edits in those files and resolved Configurate graph baseline, CP6.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Low

**Rationale:** The work consists of a reference check and four localized cleanups.

```text
In MCXboxBroadcast, inspect gradle/libs.versions.toml and all tracked Gradle scripts on the current branch. Verify the resolved Configurate graph before removing the unused libraries.configurate-core alias and versions.configurate-core key. Keep the Configurate modules still selected transitively and the interface annotation processor. In core's models/ws/MessageType.java remove obsolete commented enum entries while preserving live wire values. In CoreConfig.FriendSyncConfig.updateInterval describe friend polling, and in README.md Standalone install step 3 refer to the standalone process. Verify the recent response/config/release changes are already integrated before editing overlapping files. Keep scope limited to these cleanup items. Run build, git diff --check, the tracked tests and the same Configurate dependency insight after the edit. Default to one agent. Report Changed Files & Improvements, Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable. Give one line per file/group, at most 100–200 words, no diffs or full logs.
```

### 14. TEST-02 — Run integrated release-candidate validation

**Scope and grouping** Both shipped JARs, test reports, older persistent data, platform startup/stop, publication dry runs and real-client checks where available. Run interacting regressions once on the candidate. **Prerequisite and validation** Integrated behavior in PATCH-01–12 and the CP1–6 focused checks, CP7.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Most checks have deterministic fixtures and established manual acceptance criteria.

```text
Validate the integrated MCXboxBroadcast release candidate. Confirm the checkout has atomic contained storage, safe media sync, isolated Geyser auth, single-owner lifecycle and friend queue, robust Xbox responses/rotation, generation-safe launchers/sub-accounts, scoped history ownership, validated release inputs and tracked Gradle tests. Build clean with the repository toolchains, run all tests and git diff --check, inspect both Shadow artifacts and resolved runtime graphs, lint release workflow and dry-run the installer without publishing or tagging. Reuse existing tracked tests and packaged checks for cached/migrated/failed login, optional webhook and image paths, config migrations, sub-account cancel and re-add, rate limits, expiry partial failures/restart and preserved SQLite rows. With available authorized test accounts and servers, verify Standalone and supported Geyser setup, auto/custom TCP port and separate UDP listener, presence and discovery, real Bedrock join, controlled local signaling failure/recovery, 90-minute RTA behavior via tracked accelerated cases and live observation if feasible, rotation grace and child rejoin. Check process shutdown/restart and files on Windows and supported Linux/native targets where available. Use synthetic or disposable data, and record each platform and live check as passed, failed or unverified with reasons. Investigate failures within the changed behaviors and report them for the owner; keep unrelated review or edits outside this run. Default to one agent. Report Changed Files & Improvements (state if validation-only), Validation (tests/build PASS, FAIL or NOT RUN with details), and Skipped, Failed, or Deviated if applicable in 100–200 words or fewer. Omit diffs and full logs.
```

## 8. Testing & Validation Checkpoints

Run scoped tests at patch completion. Group administrator and Bedrock checks at CP4, CP5 and CP7 so one working staging setup can cover several patches. Use the Gradle wrapper, with JDK 21 for the build and the build-logic JDK 17 toolchain. Run `git diff --check` for each patch. Keep fixture files anonymous and measure before/after on the same environment and inputs. Separate build success, offline behavior, packaged artifact behavior and live service acceptance in results.

| Checkpoint and timing | Method and setup | Steps and expected result | Block the next dependent step if |
|---|---|---|---|
| **CP0** after TEST-01 | Automated baseline. Fresh checkout and standard wrapper. | Run `:core:test` and `build`. Confirm a named test ran and both Shadow JARs were produced. A second run needs no special local probe paths or services. | Test discovery is empty or CI no longer builds an artifact. |
| **CP1** after PATCH-01/02 | Unit/regression, temporary files and scripted gallery. Optional administrator media check with disposable account. | Load an existing valid cache and account list. Inject a failed write through a fixture and verify prior bytes, success feedback and state after restart. Confirm only account-owned files are removed; adjacent sentinels survive. Exercise current image match, new upload, unsupported/corrupt image and failed response. Compare request counts on a fixed five-image fixture and during unchanged repeat/recovery. Expect unrelated images intact and the broadcast independent of media health. | Any unrelated media/files change, a failed save reports success, or image sync can block session readiness. |
| **CP2** after PATCH-03/04 | Unit and packaged integration. Inspect actual extension JAR and fake classloader, scripted cached/migration/auth states and local webhook receiver. | Count duplicate refresh attempts and listener calls. Exercise cancellation, expired grants, typed verification-required result, bad template, slow sink, non-2xx and escaping. Check the extension uses the intended HTTP executor and decodes supported response encodings with isolated dependencies. Provisioned administrator can verify fresh/cached auth in Geyser later at CP7. | Extra login/callback on the same generation, optional host transport lookup, invalid encoded response, credential or code leakage, or failed webhook prevents intended sign-in. |
| **CP3** after PATCH-05/06 | Deterministic regression and local integration. Use the existing probe scenarios, fake clocks/transport, synthetic MPSD responses, and normal loopback signaling. | Baseline session API calls and elapsed/deadline time for failed transport and successful reconnect. Verify targeted recovery with one active owner, 90-minute deadline preservation, a bounded retry and clean stop with queued or in-flight work. Drive bad/unknown replies, absent nonce acknowledgement, retry with identical roster, rotation failure, 28-member rollover and 30-second grace. Assert complete parent snapshots, old-session behavior, redacted dumps, successful rejoin and zero post-stop writes. | Deadlines reset after targeted recovery, requests ignore a cooldown, shutdown leaves work behind, or rollback exposes a partial publication. |
| **CP4** after PATCH-07 | Config/unit, loopback integration, platform administrator smoke. Test Windows command line and a supported Geyser instance when available. | Verify migrated/empty configs, preserved operator notes and keys, explicit endpoint overrides, listener and separate signaling TCP ports, and invalid values with actionable config errors. Verify missing status and reachable signaling are distinct. Exercise empty and formatted MOTD, consistent counts, console commands before/after readiness, restart while starting, cancellation, and stop after setup failure. | A valid deployment chooses the wrong target, startup silently stalls, restart updates the wrong manager, or stop leaves a generation running. |
| **CP5** after PATCH-08/09/10 | Deterministic concurrency/regression with temporary SQLite and mocked friend service. Administrator staging pass when available. | Barrier-test remove/re-add and stale completion. Verify duplicate triggers schedule one worker and that rate-limited add/remove do not spin or overwrite newer work. Seed duplicate XUIDs across four accounts, take baseline SQLite statement counts and compare one full sweep, a partial failure and recovery across restart. Verify fresh activity supersedes expiry, saved/retrying accounts stay protected, a child can stop without closing root history, and root closes cleanly. | Old work changes replacement data, recent players are removed by stale expiry, a partial operation loses its cutoff, retry traffic is unbounded, or legacy rows fail to load. |
| **CP6** after PATCH-11/12 | Packaging, static checks, dependency review and release/installer dry run. Windows and an available supported Linux runner. | Inspect official advisory data versus resolved/shipped graphs and verify class/native ownership, JDK target, wrapper checksum and both JAR names. Exercise successful and failed download/replace, no tags, invalid/non-numeric tags where present, concurrent release requests, and partial same-version resume in isolated fixtures. Check the Docker build and SQLite/JLine bootstrap on available Linux architectures. Compare Configurate graph before/after removing the alias and check the egg imports. | Existing JAR can be overwritten by a failed transfer, releases can collide or misstate compatibility, runtime dependency ownership is incompatible, or a supported artifact stops starting. |
| **CP7** TEST-02 after integration | Full build, automated integration and real-client checkpoints. Use authorized test accounts, supported Bedrock/Geyser and disposable state. | Complete the checklist below. Report platform coverage, test result and observed evidence per case. Capture request counts for recovery, duplicate friend events and media sync against the earlier fixtures; regressions need a concrete explanation or fix. | Automated integration fails, new artifact breaks an existing supported platform, or a release claim depends on an unverified required manual check. |

**Baseline metrics.** The baseline gallery can download up to one image per returned entry before deciding to upload, and performs that sync during full session creation. Measure downloads and writes per unchanged image and recovery to verify savings. Friend expiry reads at most one history entry per visited friend in each account until a duplicate falls into the expired set. Use statements per distinct XUID per sweep, HTTP requests per friend event/retry, and recovery attempts/publication calls per controlled loss as the primary metrics. Record elapsed time with the same simulated wall clock or loopback setup. No production traffic benchmark was run during the review.

### Final coordinated regression checklist

- **Automated unit and regression** Run the tracked suite in a fresh checkout. Confirm the fixture-covered behavior in CP1–5 and that both outputs package the expected dependencies. Use the same release candidate artifacts for platform startup and actual client checks.
- **Administrator on Windows and available supported Linux targets** Start from fresh config and a copy of older cache/config/history. Verify endpoint override precedence, valid cached credentials, invalid config messages, console permissions/arity, restart, age-verification status, cancellation, sub-account add/remove/re-add and shutdown. Check local filesystem and native SQLite after repeated restart. Include Linux ARM64 container startup when a supported runner is available.
- **Administrator on Geyser** Verify extension loading with an independent TCP signaling port, with default port and wildcard binding, and with explicit remote override. Check passthrough MOTD/status, sign-in, host classloader, safe shutdown with zero offers and with a normal join in progress, and restart with current config.
- **End user on Bedrock** With test accounts and expected privacy settings, find the world in Friends, verify the advertised name and counts, join through Standalone and Geyser, and join again after a controlled interruption of the local signaling connection. Verify friends and sub-accounts still point at the current session after rollover/renewal, with an existing in-progress join preserved through the grace window. Check invite and configured expiry behavior with test accounts.
- **Release candidate** Verify media preservation and webhook failure boundaries, review artifact and dependency evidence, and run installer/workflow dry runs without external publication. Carry forward every failed or unavailable required live check as a specific release-validation gap.

## 9. Finding-to-Patch Coverage Matrix

Each finding is counted once. P2-04's complementary relay and webhook log cleanup is tracked under P1-13/P1-11 and gets one owner per surface. The confirmed cleanup table in §4 is the supplementary map and links every removal to the owning prompt and its validation. Deferred public API, protocol and compatibility candidates stay outside the finding count and patch scopes unless their prerequisites are verified.

| Finding ID | Priority | Implementation Patch | Run Order | Validation Checkpoint |
|---|---|---|---:|---|
| P0-01 | P0 | PATCH-01 | 2 | CP1 |
| P0-02 | P0 | PATCH-02 | 3 | CP1 |
| P1-01 | P1 | PATCH-01 | 2 | CP1 |
| P1-02 | P1 | PATCH-04 | 5 | CP2 |
| P1-03 | P1 | PATCH-03 | 4 | CP2 |
| P1-04 | P1 | PATCH-07 | 8 | CP4 |
| P1-05 | P1 | PATCH-07 | 8 | CP4 |
| P1-06 | P1 | PATCH-05 | 6 | CP3 |
| P1-07 | P1 | PATCH-06 | 7 | CP3 |
| P1-08 | P1 | PATCH-08 | 9 | CP5 |
| P1-09 | P1 | PATCH-09 | 10 | CP5 |
| P1-10 | P1 | PATCH-10 | 11 | CP5 |
| P1-11 | P1 | PATCH-04 | 5 | CP2 |
| P1-12 | P1 | PATCH-11 | 12 | CP6 |
| P1-13 | P1 | PATCH-05 | 6 | CP3 |
| P1-14 | P1 | PATCH-06 | 7 | CP3 |
| P2-01 | P2 | PATCH-02 | 3 | CP1 |
| P2-02 | P2 | PATCH-10 | 11 | CP5 |
| P2-03 | P2 | PATCH-11 | 12 | CP6 |
| P2-04 | P2 | PATCH-06 | 7 | CP3 |
| P2-05 | P2 | PATCH-07 | 8 | CP4 |
| P3-01 | P3 | PATCH-12 | 13 | CP6 |

**Totals** 22 findings (P0 2, P1 14, P2 5, P3 1), 12 implementation patches, one testing infrastructure patch and one dedicated validation patch.
