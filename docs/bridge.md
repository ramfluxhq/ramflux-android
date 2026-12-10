# Android SDK bridge

The bridge uses Kotlin coroutines over JNI and the SDK's C ABI v2. All business
operations go through the shared supervisor. Native callbacks, sockets, a second
account runtime, UniFFI and UI components are absent.

The two Android libraries are `:core:sdk` (transport, cancellation, bounded event
Flow, lifecycle ownership, Keystore wrapping and storage policy) and `:core:data`
(repository interfaces and forwarding implementations). Convention plugins own
build configuration; dependencies and versions live in `gradle/libs.versions.toml`.

## Build

Use JDK 17, Android SDK 36, NDK 28.2.13676358, SDK CMake 3.22.1 and cargo-ndk.
The pinned SDK owns the mobile SQLCipher/OpenSSL build and locks its dependencies.
Perl, make and Python 3 are required. No host OpenSSL or software vault is substituted.
Install `aarch64-linux-android` for the product repository's pinned Rust toolchain.
Set `ANDROID_HOME`, `ANDROID_NDK_HOME`, `CARGO_TARGET_DIR` and `RAMFLUX_CORE_DIR`.
The last variable must point to the product checkout containing the v2 exports.
The build consumes that build's generated cbindgen header, never a handwritten
ABI declaration. Only arm64-v8a is packaged; both ELF libraries are checked for
16 KB LOAD alignment. The persistent Cargo target belongs to the build operator.

```sh
./scripts/build-native.sh core/sdk/build/generated/native check
./gradlew :core:sdk:assembleRelease :core:data:compileReleaseKotlin
./gradlew :core:sdk:testDebugUnitTest :core:data:testDebugUnitTest
./gradlew :fixtures:packaging:assembleRelease lint
python3 scripts/check-packaged-alignment.py core/sdk/build/outputs/aar/sdk-release.aar fixtures/packaging/build/outputs/apk/release/packaging-release-unsigned.apk
```

Kotlin compile/unit tests do not need native artifacts. Native assembly and lint
require the pinned SDK checkout and native toolchain. The native-packaging CI job
builds the real AAR and a build-only, non-UI APK consumer. It extracts and checks
every packaged ELF and runs `zipalign -c -P 16` on the APK; the fast Kotlin job
runs independently. A missing native dependency fails the native job.
Native packaging defaults to the SDK shipping profile `ffi-release` (release
optimisation, LTO and codegen, with panic=unwind). The packaged marker stays
`release`. Line tables and symbols are retained in separate `.dbg`
artifacts under `core/sdk/build/generated/native/symbols`, then packaging copies
are stripped with NDK tools and linked to their debug files. Cargo target outputs
and the original JNI build remain unstripped. CI uploads symbols separately.
The guard requires the packaged profile marker, rejects packaged DWARF sections,
and prints each library's measured bytes and the unchanged 256 MiB extraction
bound. The native CI gate assembles release AAR/APK artifacts; debug builds may
also consume the stripped release native binaries. For explicit development-only
native builds, set `RAMFLUX_NATIVE_PROFILE=dev` and check with `--profile dev`;
that is not shipping-profile acceptance.
No placeholder library, skipped native build or emulator software vault is used.

## Ownership and cancellation

`AndroidCoreHost.create(context, expectedDescriptorFingerprint)` derives a path below credential-protected
`noBackupFilesDir`. The fingerprint must come from the host binding built against the SDK descriptor,
not from a runtime negotiation echo. A mismatch fails before opening a data root.
The open config also carries the optional `username_directory` trust pin (`url`, `id`, `public_key`, `generation`),
provisioned by the build through the Gradle properties `ramflux.usernameDirectory.url`, `.id`, `.publicKey` and
`.generation` (all four or none; no environment variable is read on a phone, and without a pin usernames are refused with
`directory_unavailable`), and the `diag` object of the SDK diagnostic log (`<data root>/diag/`): debug builds ask for level
`debug`, the realrun build also names its build class `realrun`, release builds keep the SDK defaults. `SdkStatus` and its
typed names are generated from the pinned C header by `scripts/sync-sdk-policy.py`; a refusal carries the SDK's `name` and
`reason_code`, and a bare status falls back to the table's name.
Negotiation also compares the complete method policy (version, method names,
capabilities and all secret flags) with the pinned generated table. A missing or
changed policy returns typed `MethodPolicyMismatch` before opening a writer.
The application must await `foreground()` and `background()` on its lifecycle
transitions. Background suspends the client (`ramflux_v2_client_suspend`, C-ABI-SUSPEND-01):
the shared event pump pauses without ending its collectors, then the SDK stops networking
and closes its files while the unlocked accounts stay in memory; it completes only after
the native call returned. Foreground resumes the same client (`ramflux_v2_client_resume`)
without the account code, restarts the event pump and asks every collector to reload; the
session keeps its generation, so screens and drafts stay as they were. Calls made while
suspended are refused with status 30. A new process opens with custody: the SDK reopens
every account that was not explicitly locked through its device-bound key on its own
(`account.list` reports `restore_pending` meanwhile, and the app waits for it), so neither
a return nor a relaunch asks for anything. The code is still asked at first set-up, restore,
after an explicit lock or sign-out, and to change it. An optional app lock is not part of
this build; its seam is the startup decision (`StartupDecision.kt`).

The data root is a dedicated `no_backup/ramflux` directory with mode 0700, as the SDK's
shared-root contract requires (a group- or world-accessible root is refused). Before the
first device unlock after a restart the app reports custody locked (status 31) and opens
nothing.
Repositories resolve the current host generation for every call and collection.
The host application must keep the library's backup and device-transfer exclusions,
internal-only installation and strict network-security policy in its merged manifest.

Each execute allocates one native operation/cancel token. Cancelling a coroutine
calls `operation_cancel`, then `operation_release`; it never sends the mutation
again. Before admission cancellation can prove no effects; after admission it
cannot. Reconcile the original operation ID and frozen arguments. Submit-time refusals have no effects. Poll-time loss remains unknown.
Cancel/release backpressure is retried with bounded backoff; unresolved handles
remain owned and `cleanupFailure` exposes the fault until repair or close. Message contents and secrets are redacted
from wrapper `toString()` output; the bridge performs no content logging.
JNI submit pins a preallocated output slot before native admission and returns
only a primitive status. Kotlin retains the operation token even if allocating
its reply fails. Registration uses fixed 64-slot storage; cleanup makes at most
five attempts with backoff outside the native guard. Exhaustion retains the token
and exposes cleanup pending; it never closes the client to recover a submit OOM.

Ordinary `execute` rejects all subscription methods. Only the internal `updates` creates and
owns the native subscription, and only the shared `EventHub` (`CoreClient.events`) calls it:
every repository collector shares one native subscription whose topics are the union of the
collectors' topics. Each collector has a bounded buffer of 64 events; a collector that falls
behind gets its own `resync_required` while the others continue, so a slow pane never stalls the
native pump. On native overflow or an in-band `stream.lagged` frame the hub resets the native
queue, sends `resync_required` to every collector (they reload their snapshots; their flows stay
open) and reopens (any lag reason, `backlog_overflow` included). A subscription the SDK closes
without being asked (status 26, or a native stream that ends with no terminal while the client is
not closing) is not terminal either: the SDK can drop an unread subscription with a large backlog
without a `stream.lagged` first. The hub waits a bounded backoff (250 ms doubling, at most 4 s),
sends `resync_required` to every collector and opens a fresh subscription from the journal head;
it never locks an account (the app lock reaches the session as a refusal). After six such reopens
with no event delivered between them, the collectors end with the failure. A collector whose topics
are not covered reopens with the union, and the others reload. The subscription follows one account at a time and is cancelled with its last collector.
`RepositoryTransport.resetEvents` is therefore a no-op on the SDK transport. Below the hub there
is one active native collector per core queue. Collection holds the subscription
operation token until `awaitClose` cancels the producer, then cancels/releases that
same token. Recollection and reset join preceding cleanup; a fast restart cannot
race a dying subscription. The SDK clears the previous queue on successful
reopen; the host does not reset an unobserved generation or drain queued
current-generation frames before the open completion. Account-scoped collectors
reject other accounts. Same-account
generation filtering awaits the SDK contract extension and is not an accepted
runtime boundary at this checkpoint. A host-visible subscription-close
acknowledgement also awaits that SDK extension; the pinned internal close exposes
no acknowledgement to the host. Idle polls back
off to 100 ms. Backpressure has zero additional Flow buffering. Native overflow emits
`resync_required`, never a continuous stream. Read snapshots, call
`resetEventsAfterSnapshot(terminal.subscriptionGeneration)`, then subscribe from their journal cursor. A terminal
completion has its own native credit and cannot be displaced by event overflow.

## Secret transport

The generated SDK policy marks secret input/output and one-time disclosure. An
ordinary `CoreRequest` is rejected for a confidential method before submission.
Use `SecretRequest` with a `SecretBody` built from owned UTF-8 bytes or `CharArray`
fields. Input allocations and temporary native buffers are erased on success,
refusal and cancellation. No secret body is serialized through `JsonObject`.

`executeSecret` extracts the body directly from completion bytes using a bounded
byte scanner. It never decodes the frame into a String or JSON tree. `SecretReply`
is Closeable and permits one borrowed access; consumption, exceptions and explicit
close erase its allocation. `consumeChars` decodes escapes/UTF-8 into a temporary
CharArray, passes it to the native host, then erases it. The host must not create
immutable Strings from those characters. Event payloads use the same owned type.
Errors from secret operations expose numeric status/effect, never parsed secret
error details. `check-secret-boundary.py` guards decoder entrypoints and all 231
SDK classifications of the pinned policy in CI.

### Reply size limits

The byte scanner (`ByteJson`) bounds work and memory by the reply itself, not by a
row budget:

- at most 1 MiB per reply, the SDK's frame ceiling (`MAX_FRAME_BYTES`,
  `c_abi/v2/state.rs`); a larger reply is a typed invalid-response failure;
- at most 32 levels of nesting, so recursion stays bounded on hostile input;
- at most 524,288 JSON values, derived from the byte ceiling (every value after the
  first needs its own byte plus a separator, so `[0,0,...]` filling 1 MiB is the
  densest frame and is still accepted). Scalars share one empty child list, so a
  frame costs one small offset node per value.

Unpaged list replies (`contact.list`, `contact.requests.list`) are whole snapshots
in one frame; the MLS group lists (`group.list`, `group.members`,
`group.requests.list`, `group.history`) are paged by the SDK (at most 200 rows a
page) and the data layer follows their cursors into one snapshot. Their readers decode through `ListReplyDecoder`: the parse and the row
projection run on a background dispatcher (never the caller's main thread), rows are
mapped in chunks of 256 with a cancellation check between chunks, and the reply bytes
are borrowed once and erased on success, failure and cancellation. Windowed pages are
then served from that snapshot (`SnapshotPager`).

With real-width identifiers (64-hex principal, root, link and device ids) one frame
carries about 3,070 `contact.list` rows (about 340 bytes each) and about 2,490
`group.members` rows (about 420 bytes each: a `members` entry, a `roles` entry and a
roster row per member), measured by the frame-filling data tests. A larger roster
needs a paged SDK method; until then the reply over 1 MiB is shown as a typed failure,
never truncated.

## Capabilities and integration boundary

Repository methods forward existing SDK bus request bodies; they do not invent
another message schema. `sdk-contract/ramflux_sdk_methods.json` is the exact pinned SDK policy;
`pin.json` records its immutable source revision/hash. `scripts/sync-sdk-policy.py`
reproduces classifications and repository signatures from that artifact. Account creation
uses the SDK's actual connection-local creation ceremony; joining an account from this phone
returns typed custody-provider unavailable (see below). Successful unknown message content stays successful.
SDK errors are never converted into fabricated rows or optimistic delivery success.

The pinned C ABI v2 refuses every `search.*` method before admission (`bridge_allowed`
false in the policy; `c_abi/v2/tests.rs` "local_search_is_refused_before_native_supervisor_admission"),
so local search stays typed unavailable and has no generated forwarders. The `agent.*`
methods (AGENT-IDENTITY-01) cross the ABI and are generated into `AgentsRepository`;
`agent.create` and `agent.creation.decide` are key-export class methods admitted
because the client opens with `allow_secret_exports`. Stranger reports and batch
decisions have no SDK method; their app-side interfaces return typed unavailable
results, as documented in [client capabilities](client-capabilities.md).

Inviting another device from this phone works in-process: settings, "Link a new device",
calls `device.pair.begin` (every linked-device capability, a seven-day lease), follows
`device.pair.status`, sends the short-authentication-string comparison with
`device.pair.confirm` and, after the host confirmation, `device.pair.approve`; leaving the
page cancels an unfinished ceremony with `device.pair.cancel`. The invitation token is read
out of the reply as owned bytes (`PairingMetadataReader`), kept as erasable characters, drawn
through `LtrSecretWords` only, covered while the window is not focused and erased once the
joining device has used it. The token is shown as a QR code (`KitQrCode`, ZXing core 3.5.4,
Apache-2.0): it is encoded from the erasable characters through an owned UTF-8 buffer into a
byte-mode symbol (level M, or L when M does not fit; the UTF-8 ECI only for non-ASCII), with the
segment, padding and Reed-Solomon interleaving built in buffers the app erases and only symbol
placement and mask scoring delegated to ZXing (`ErasableByteEncoder`, in ZXing's package because
those are package-private; ZXing's public encoder takes an immutable String). The module matrix lives
in the view model, is lent to the Kit for each draw and erased with the token. Reed-Solomon
temporaries inside ZXing are not reachable and are left to the collector. "Show as text" switches to
the numbered text chunks; an invitation too long for version 40 is shown as text only.

Backup and restore run on the phone (`account.backup.create/jobs/cancel`,
`account.restore.verify/install`). The SDK admits backup jobs only from an attended
connection (`bus/backup_jobs/routing.rs`): the shared event subscription therefore carries
`attended_frontend: true` (the app subscribes only while a screen is shown); with no account
the screen subscribes to the account-less backup-job stream. The archive has its own
passphrase (at least 15 characters, not a common password, `passphrase/archive.rs`). Archives
are written to and read from `noBackupFilesDir/backups` only; a finished backup is handed to
the user with the Storage Access Framework (create document) and the private copy is removed;
an archive to restore is copied in with the 256 MiB limit checked against the declared size and
again while copying, and removed when its job ends. Install merges into an existing account
(host confirmation, no code) or restores a new account with a new six-digit code. Restore is
reachable from onboarding ("Restore from a backup") for a fresh install.

## Local test node (debug builds only)

Release builds accept only `https://` discovery origins. Debug builds also accept `http://` when the host is a
loopback address (`127.0.0.0/8`, `localhost`, `[::1]`), the emulator's alias for the host machine (`10.0.2.2`) or a
private-range IPv4 address (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), so the local node on a developer
machine can be added. The switch is the build-type constant `BuildConfig.LOCAL_NODE_HTTP` of `:core:data` (true in
`debug`, false in `release`), read by `DiscoveryOriginParser.preview`, which `DefaultNodeSetupRepository.discover`
re-checks; nothing at run time can turn it on. `OnboardingDataTest` checks the rule for both values and that the
constant follows the build type (`testDebugUnitTest` and `testReleaseUnitTest`). An address typed without a scheme
still becomes `https://`, so a tester types the `http://` prefix. Discovery over HTTP stays authenticated by the
Ed25519 signature the operator key pin checks.

No network-security configuration is added: discovery, gateway and relay traffic comes from the SDK's native
sockets (reqwest, quinn), which Android's cleartext policy does not govern, and the release manifest keeps the
library's strict policy (`cleartextTrafficPermitted="false"`) unchanged.

To use the node from an emulator, the node must advertise addresses the emulator can reach: `127.0.0.1` inside the
emulator is the emulator itself, and the SDK uses the signed record's addresses as they are. The node is therefore
initialised with the host machine's LAN address (the node's advertised host set to `<LAN IPv4>` and its bind address
to `0.0.0.0`, as the node's own deployment guide describes, then reset and start the node), and the tester types
`http://<LAN IPv4>:8482` in the app (a private-range address, accepted by debug builds). `http://10.0.2.2:8482`
reaches discovery, but the gateway and relay addresses in the record would still name `127.0.0.1`.

## Notifications

Local message notifications are groundwork only. While the process is alive with an open session and the
app is not resumed, `MessageNotificationDriver` follows the conversation directory's topics through the
shared event hub (never `*`), re-reads the first `conversation.directory` page of the active unlocked
account on each change and compares unread counts: the first read is the baseline, a grown count
notifies, muted conversations are skipped. The notification says only "New message": no sender, title,
text or conversation id; the tap carries a random token that an in-memory map (`NotificationRoutes`)
turns back into the conversation, opened through the shell (a locked session shows the unlock first, a
different active account drops it). The app never asks for the notification permission here and posts
only when notifications and the message channel are already allowed; release builds (which set
`FLAG_SECURE`) hide it on the lock screen (`VISIBILITY_SECRET`), debug builds post it private with an
equally generic public version. Only conversations on the first directory page (100 rows) are compared.

The app creates four notification channels (`OsPermissionsRepository.createChannels`): `messages` (high importance,
private on the lock screen), `calls` (high importance with the default ringtone, `USAGE_NOTIFICATION_RINGTONE`
and vibration, public on the lock screen so a generic incoming call can ring there), `missed_calls` (default
importance, private) and `system` (low importance, silent, private). A channel keeps the importance it was
created with, so an install that predates these settings keeps its old channels; each application id has its
own. The permission `USE_FULL_SCREEN_INTENT` is declared in `:push:impl` (which also posts the test ring with it) so that the incoming-call
row of the permissions page can read and offer the special access on API 34 and later.

Known beta limitation: the client is suspended while the app is in the background (no network or open files;
the unlocked accounts stay in memory), so no event reaches the app after it stopped and nothing is posted then. Real background
delivery needs the node's push and background-delivery design (request R21: what the node sends, what a
phone may decrypt or must fetch, and the wake path) and, for incoming calls, the call wake of request R28.
No Firebase Cloud Messaging or other push dependency is added until that design exists.

Joining an existing account from this phone (`device.pair.join`) uses the pinned SDK's
in-process credential channel: `ramflux_v2_set_credential_provider` installs a native callback
(`credential_jni.cpp`) that answers `device.credential.request` (`unlock` for app-lock
re-authentication, and `setup` for `device.pair.join`, writing both passphrase and confirmation
into SDK-owned buffers). `DefaultAccountSecurityRepository.joinPairing` encodes the canonical
`Join` body via `SecretFields.rawJsonObject` and drives `OnboardingPage.PAIR` through SAS symbol
comparison (`device.pair.confirm`), status polling (`device.pair.status`), and cancellation
(`device.pair.cancel`).

Card sessions (`card.session.open/update/present/event/slot/submit/suspend/resume/dispose`)
are in the pinned policy and cross the bridge through the ordinary execute and secret
transports (`event`, `slot` and `submit` take secret bodies). The native build enables the
SDK's `card-runtime` feature (`scripts/build-native.sh` builds with `--features card-runtime`),
so `negotiate` advertises `card_runtime` (ABI 5) and cards are available. The client reads
that object into `CoreCapabilities.cardRuntime`; without it cards are unavailable. Surface
discovery uses `surface.list`; the card state machine lives in `core/data` (`cards/`):
`CardSessionClient` makes the typed bus calls, `CardTree` applies mutation batches atomically,
`CardSessionPool` keeps at most 2 resumed and 24 held cards per account and suspends every
resumed card on background (or app lock), resuming the most recent ones on foreground.

The test-only card gallery binds the standalone card runtime (`ramflux_card_*`, ABI 5) and the bundled trust
package (`ramflux_v2_card_trust_package`) through `libramflux_card_fixture.so`, built only with
`RAMFLUX_CARD_FIXTURE=1 scripts/build-native.sh <out> build` (`core/sdk/src/main/cpp/card_fixture_jni.cpp`,
CMake option `RAMFLUX_CARD_FIXTURE`). The realrun build type packages it from `<out>/card-fixture/`; the release
library and APK never contain it. Every card call runs on one renderer thread, and the callback JSON is copied
before the call returns.
`ramflux_v2_card_trust_package` is exported but not bound: the trust package belongs to the
test-build gallery only.
Unified edit/reaction/reply operations follow the SDK message-unification contract. Deferred video, group calls, screen sharing, channel/thread/post
flows remain outside this module's acceptance.

The Keystore helper is reused from the earlier Android platform implementation.
It accepts only verified TEE/StrongBox AES-GCM keys; only
`StrongBoxUnavailableException` permits fallback to TEE. Background keys require
no user authentication; presence keys require a fresh CryptoObject authorization.
`KeyWrapping` implements typed errors and a background round trip, never rekeys
on unwrap, and erases temporary plaintext. The host custody provider seals vault
records with that non-exportable background key and opens the client through
`ramflux_v2_client_open_with_custody`. Ciphertext lives in no-backup storage.
A software keystore is refused; there is no software vault. Physical hardware
and real lifecycle acceptance are distinct from compile and JVM unit checks.
