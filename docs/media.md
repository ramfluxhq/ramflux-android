# Media on Android

Images, animated images, videos and files travel as SDK attachments (`attachment.prepare.*`,
`conversation.send` with `prepares`, `attachment.import.*`, `attachment.revoke`). This page states what the Android
client does.

## Modules

- `:core:data` owns the SDK calls (`DefaultMediaRepository` over the generated `AttachmentsRepository`
  forwarders), the store, the auto-download policy, refusal mapping and the application transfer queue
  (`MediaTransfers`). Attachment references and the `next_before` paging cursor come from the SDK read-model
  reader (`MessageHistoryMetadataReader.page`); the data layer does not parse the page a second time.
- Drafts and media register with `AccountScopedStores` (Hilt set contributions in `ChatDataModule`), so
  both are erased before an account leaves the device.
- `:core:media` owns decoding and encoding on the device: `ImageDecoder` for still and animated images,
  Media3 Transformer for video transcoding, Media3 ExoPlayer for playback, BLAKE3 for the prepare digest.
- `:feature:chat` renders bubbles, albums, the viewer, the send preview, the gallery, forwarding and
  the storage screen (`MediaStorageRoute`, also shown from the chat menu).

## Sending

| Kind | What leaves the device |
|---|---|
| Still image | Pixels re-encoded (JPEG 82, PNG with alpha), long edge 2,560 px, no EXIF, GPS or name |
| GIF, animated WebP | Every frame's bytes, cleaned file to file of comments, profiles, EXIF, XMP and application blocks other than the loop count; named `IMG_<time>`; up to 15 MB as an animation, larger as a file; one that cannot be cleaned is not sent |
| Video | MP4 (H.264, AAC), long edge 1,280 px, about 2.5 Mbit/s, no container metadata; refused above 10 minutes or 200 MB after compression |
| File | The bytes, up to 2 GiB |
| Camera photo | As a still image; the capture file is deleted after re-encoding |

Each photo, animated image and video carries its pixel size, its length (video), the animated flag and a JPEG
thumbnail of at most 320 px and 16 KiB made on this phone from the bytes that leave it (`attachment.prepare.finish`).
The thumbnails of one message fit the budget `attachment.limits` publishes (encoded ceiling less the caption and 1 KiB
per item; 96 KiB before the method exists); the largest are dropped first.

Up to 16 items form one message (album). Forwarding imports each item if needed and prepares it again
for the new conversation; keys and grants are never reused. Group conversations are
offered when their directory row carries `group_id`, which the attachment prepare needs.

## Receiving and playback

Nothing from untrusted senders is downloaded or decoded until tapped. Received boxes take their shape from the
declared size and show the declared length. Videos never play in the timeline; in the viewer a video plays while it
downloads: `ImportDataSource` serves Media3 from `attachment.import.read` spans of at most 512 KiB (no cache data source,
no file), a seek past the verified part buffers until the core fetches that segment, and the scrubber shows the
verified prefix. A finished download is written into the store by `attachment.import.export`. Animated images play only
while at least half visible, at most two at once, and not with animations removed or battery saver on.

Transfers show a whole percent from `attachment.transfer.changed` (uploaded or verified bytes over the total of the
current generation, never decreasing), indeterminate until the first event. Uploads and downloads pause and resume
(`attachment.transfer.pause/resume`). Only the person's pause holds: it is a fact of the sealed outbox entry, never of the
core. A send the core paused on its own (a lock drained it) is resumed while the account is open, and a refused automatic
resume is ignored; the person's Resume always reaches the core.

Media work acts for an account only while it is open (`MediaGate`): a new queue holds no account; an account opens when
the session reads its app lock as open for the account the window shows, or when it is admitted on purpose (unlock,
switch, sign-in) while the lock reads open. Lock now of one account, sign-out and removal close that account; any
app-lock state that is not open (locked, a refusal the SDK raised, or not read yet, which includes every return from the
background and a cold start) closes every account open in the queue, and so does the session leaving OPEN. The outbox
store refuses to read or write a closed account's sends and delete records until the account opens again. Every opening starts a new epoch; each step captures it and asks the gate
before every SDK call and after every wait, so the answer of a call made before a lock is never acted on. Each opening runs
one pass: learned message ids reach the delete journal, revokes still pending are asked again, uploads the core lists as
paused on its own are resumed (never one the person paused), every delete for everyone continues, and interrupted
downloads restart. Queued sends go again when their chat is open.

Cancel while a send prepares (its request has not left) marks it cancelled, shown neutral with "Send again" and
"Delete". Any send whose request may have left (its prepares were recorded) ends only through "Delete for everyone",
after confirmation. The prepares and the exact `conversation.send` request are written to the sealed outbox before the
request goes, whether or not its chat is open. The delete is recorded first in the account's sealed delete journal and
runs in the application queue:

1. a message id the client already holds (the send's own success, or an earlier run) goes to step 5;
2. each prepare is read; one that is `cleaning` or `fenced` is never cancelled again (a second cancel would turn
   `cleaning` into `fenced`). Every other one is cancelled, and the cancel's answer is the state used. Every cancel the
   client issues reads first in the same way, except the purge at sign-out and removal;
3. a state that cannot be obtained stops the run (it continues at the next open); a prepare the core no longer knows
   leaves it undecided; a `fenced` prepare proves the message was never delivered, and the row goes with no further call;
4. only when every prepare reads `cleaning` and the exact request is held, the request is sent again under its key. A
   completed send is answered from the core's record with its message id; anything else is refused before any upload;
5. with the id: delete for everyone under `delete:<operation>`, then `attachment.revoke` (asked again at the next open
   while the core reports the retirement pending).

A media row whose request may have been issued never offers a plain Cancel or a local discard; its cancel is "Delete for
everyone". A retry keeps its operation key. A new key is used only when the row's own cancel (read first, `cleaning` and
`fenced` skipped) leaves a prepare `fenced`; when every prepare reads `cleaning`, one is unknown to the core or none is
recorded, the row keeps its key and becomes "Sending stopped." / "It may have reached the chat." with "Delete for
everyone" and "Remove from this phone" and no Retry (today on `expired`); a decision without an answer changes nothing.
"Remove from this phone" of a message whose id is known also sends the scope-local delete under `remove:<operation>`.

The send's own refusal is never taken as proof. Every other outcome is undecided: "Not deleted for everyone." and "It may
have reached the chat." with Retry (the procedure again, never a send) and "Remove from this phone" (after a confirmation,
local only). A message id the procedure learned is kept, so Retry deletes it. Another run of the same key still admitted
in the core (`reason_code` `OperationReconciliationRequired`) is waited for a bounded time; a send suspended in the
background (status 30) or drained by a lock waits under its key instead of showing "Not sent". Refusal codes map to their
own words; `authority_unavailable` on a send waits and goes again, and the contact-card hint appears only after a second
refusal while connected.

## Storage and eviction

Decrypted files live under `noBackupFilesDir/media/<account>/media/<conversation>/<message>-<index>`
(every part hashed). The automatic policy (`MediaRetention`):

- decrypted originals are never removed silently; after the 24-hour relay window the local copy may be
  the only one. They go when the person clears them on the storage screen (with confirmation), the
  message is erased or revoked, or the account is removed;
- staged outgoing files older than 24 hours (the prepare hard deadline) are removed;
- decoded images and poster frames live only in a memory cache bounded by bytes and are dropped on lock;
- hand-over copies for sharing and camera captures are removed the next time those folders are used, and on sign-out and
  account removal.

Sign-out and removal first stop the account's transfers in the queue and wait for them, cancel every download the core
still holds for it (live handles, download markers and `attachment.transfer.list`), then erase its media folder; until
the account is admitted again nothing recreates a folder of it.

## Background transfer

Imports and uploads run over the SDK's live gateway session inside the app process. Both keep durable SDK records:
a pending download leaves a marker beside its store file (hashed name, sealed with a Keystore key, protected storage)
and starts again after unlock
under the same operation id, keeping its verified segments (an expired one-hour import lease starts once more under a
new one); a send waits in the sealed outbox with its operation id, its pause and its percent. WorkManager cannot
continue them after the session closes, because nothing can open the account without the person.
Downloads and uploads therefore run in the application queue (`MediaTransfers`): they continue when the
chat closes and end when their account closes. `MediaTransferService` (a `dataSync` foreground
service, declared in `:feature:chat:impl` and allowlisted in `scripts/os-service-allowlist.json`) keeps
the process in the foreground with a notification naming no file or person while the queue is busy.
