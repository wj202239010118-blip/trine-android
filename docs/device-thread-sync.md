# Shared Trine Threads Across Devices

## Goal

The phone and desktop are peers in one account. A conversation has one Thread ID;
each Turn records which device requested it and which device executes it.

## Phone execution path

```text
CloudDeviceBridge
  -> register this phone in /api/devices
  -> long-poll /api/device/{id}/next
  -> RemoteTaskHub.start(taskId, threadId, input)
  -> local TaskService / agent loop
  -> report running / needs_input / done / failed
```

`requestId` is the Worker Turn ID, so retries and process restarts deduplicate the
same task. `threadId` is the local conversation ID, so the phone's drawer and the
Worker address the same logical thread.

## Phone session list

`CloudDeviceBridge` periodically reads `/api/threads` and projects remote Turns
through `ConversationStore.mergeRemoteThread`. Identity is `Turn.remoteTaskId`, so
a locally executed task is updated instead of duplicated. Remote project names
are matched to local projects by name, creating a local project group when needed.

The projection is intentionally lossless for locally executed work: cloud status,
device provenance and timestamps are merged into the existing Turn without
discarding its run record, steering notes, capability groups, media or other
agent-owned context. Later model turns see which device requested and executed a
shared Turn, so cross-device continuation does not look like unattributed history.

## Device selection

The existing chat device picker now sends `targetDeviceId` into the shared Turn API.
`auto` ranks online devices by declared capabilities. An unfinished Turn can be
reassigned to another online device without creating another Thread.

## Account entry

Settings exposes the Trine account as the shared device library. A fresh install can create
an account, or sign in to an existing one, without manually adding an MCP server:
the app provisions the deployed account-service endpoint on demand. Successful
authentication owns the encrypted provider vault and registers the current phone
in the same account device library. Signing out removes this phone from that
library first, then clears the session token, local vault binding and device
credentials.

Account login is email-only: the app requests a short-lived code, the Worker sends
it through the Trine relay on the Alibaba Cloud host, and verification creates the
account session. Device pairing is a separate authorization flow; it never doubles
as account authentication.

The library lists every device in the account with its online state and the
allow-control switch. Any online device with allow-control enabled is directly
eligible for task routing; a disabled device keeps its identity but receives no
tasks.

## Input and interruption

- `needs_input` is a Turn state, not a new conversation.
- An answer can arrive from the phone UI or from another signed-in device.
- The phone keeps a background watcher on the local task while the poller remains
  available to receive the remote answer.
- Lease renewals prevent duplicate execution; an expired running lease returns to
  `queued`.

## Artifact boundary

The Worker stores artifact metadata, not bytes. Source-device transfer endpoints
remain the file data plane. This avoids routing large files through the chat event
log or Cloudflare Worker memory.
