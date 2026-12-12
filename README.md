# FiestaStorageHelper

Paper plugin prototype for reporting player positions, chunk access, and loaded-region snapshots to the Fiesta storage daemon. It also provides `/fstorage status`, `/fstorage pin`, and a cached movement guard for regions the daemon reports as unavailable.

## Current boundary

This plugin is not installed on the live server. It was loaded on a disposable Paper 1.21.11 server bound to loopback; with no daemon endpoint, `/fstorage status` returned `Storage daemon unavailable. Try again later.` The daemon-side v1 IPC protocol and an index-backed handler prototype are implemented, but no daemon process or recall worker serves them yet. It does not move or delete region files.

The movement and teleport listeners are supplementary only. They use the last daemon snapshot and cannot guarantee safety when the snapshot is stale or when chunks are loaded by plugins, Chunky, console commands, or other server paths. A mounted region filesystem with a durable marker and fail-closed recall remains required before any region can be offloaded. Do not enable eviction based on this plugin alone.

The plugin sends no player names or UUIDs. Its local Unix-socket requests carry current positions and velocities, complete loaded-region snapshots when they fit the limit, region access timestamps, and explicit pin or recall requests. Loaded-region data is informational: neither the plugin nor the daemon acquires a chunk-load barrier, and it cannot authorize eviction. The socket server validates the protocol, enforces file permissions, and bounds each request and response to 1 MiB.

Loaded chunk tracking uses Paper's `ChunkLoadEvent` and `ChunkUnloadEvent`. Paper tracked a regression where these callbacks stopped firing in an early 1.21 development build; the upstream fix was merged in [Paper PR #11104](https://github.com/PaperMC/Paper/pull/11104). This history is why event behavior still needs a test against the exact server jar before any offload trial. Snapshots aggregate chunk counts by region, so each half-second IPC update sorts the set of loaded regions instead of walking every loaded chunk.

## Build

Build with Gradle and Java 21 or newer:

```sh
./gradlew test pluginJar
```

The Paper API is a compile-only dependency. The output plugin jar includes its JSON runtime dependency. Install only on a disposable Paper 1.21.11 server after the daemon protocol and failure cases have been tested.

## IPC line format

Each request and response is one UTF-8 JSON object followed by a newline. Protocol version is `1`. The daemon must support:

- `players`: accepts a player-position snapshot and, when `loaded_regions_complete` is true, a complete `loaded_regions` list; returns `blocked_regions` as `{dimension, region_x, region_z}` objects.
- `access`: merges `last_accessed_ms` for region objects.
- `recall`: starts or joins an idempotent restore request for one region.
- `status`: returns a public-safe `message` field.
- `pin`: pins one region; only an operator or `fiestastorage.admin` can request it through the plugin.

Socket permissions should restrict access to the Paper and daemon service identities. Never expose this socket over TCP.
