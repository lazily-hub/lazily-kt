# lazily-kt

Native Kotlin port of the lazily reactive core — a first-class reactive binding
alongside lazily-rs / lazily-py / lazily-zig (no FFI dependency for the reactive
graph). Plus the lazily-spec IPC wire types and an agent-doc state-projection
consumer.

## Commit & Push

Commit and push completed work at the end of every turn that changed code,
tests, docs, or fixtures — do not leave finished work uncommitted. Run `make
check` first and ensure it is green; stage only the files that belong to the
change (never secrets or private customer names — see the workspace
`runbooks/private-name-hygiene.md`); write a concise commit message in the
repo's existing style; push to the current branch on `origin`. This standing
rule overrides the harness default of "commit only when explicitly asked" for
this repo.

## Architecture

### Reactive core (native, FFI-free)
Mirrors lazily-rs `Context` semantics across all three context layers:
single-threaded base (`Context`), lock-backed thread-safe (`ThreadSafeContext`),
and coroutine-backed async (`AsyncContext`).

- `Cell.kt` / `Context.kt` — the **Cell kernel** (`#lzcellkernel`, v2) and the
  reactive dependency graph. `Cell` is the **value-node concept**: a *cell* is a
  value-bearing reactive node, and the two kinds are the two concrete handle
  types **`Source<T>`** (written from outside) and **`Computed<T>`** (computed
  from upstream) — plus **`Effect`** (a side-effecting sink, outside the `Cell`
  hierarchy). Constructors: `source(v)`, `computed(f)`, `computed(f).eager(ctx)`.
- Pull-based, glitch-free refresh: a computed that reads other computeds always
observes values consistent with the current inputs.
- **Unified shared reads (`#lzrsgetarc`).** Kotlin object values are references,
so the single `Context.get` / tracked `ComputeOps.get` surface is naturally the
shared-reference read for both `Source` and `Computed`: it returns the same
current object, refreshes computeds identically, and registers the same tracked
edge, with no clone-bearing alternate API. This realizes the
`Reactive.readShared_eq_readCell`, `Reactive.trackedSharedRead_eq_trackedRead`,
and `Reactive.trackedSharedRead_registers_edge` formal pins.
  - **All cells are guarded — there is no unguarded mode.** A source write is
    `==`-guarded (an equal value is a no-op); every `Computed` is `==`-guarded so
    an equal recompute suppresses downstream (matching TC39 `Signal.Computed`).
    The former `memo` constructor is **removed** (it was already an alias of the
    guarded form); `computed` — which historically named the *unguarded* form in
    these bindings — is now the guarded default.
  - **Eager = an eager computed, not a kind.** `computed(f).eager(ctx)` attaches a
    puller `Effect` so the value is materialized by the time the invalidating
    `set`/`batch` returns. Eagerness is graph state — an `eager` bit on the node
    plus the `eagerBy` side table (keyed by computed id → puller id), cleared on
    `.lazy(ctx)`/`dispose`. Idempotent: a second `.eager()` attaches no second
    puller, so the `#lzsignaleager` double-compute is structurally unwritable.
    Predicate `isEager(ctx)`. This retires the former `Signal`/`SignalHandle`
    (kept as deprecated shims).
  - **Write protection (§3).** `set`/`merge` are extension functions declared on
    `Source<T>` only, so `computed.set(…)` is a compile error (unresolved
    reference — no receiver candidate) with no trait in sight. There is no
    kind-parametric `Cell<T, K>` genus anymore; the write receiver is the
    concrete `Source<T>`.
  - **The merge policy is runtime, not a type parameter.** lazily-rs spells the
    source handle `Source<T, M = KeepLatest>`; Kotlin has neither a zero-cost
    type-level policy nor default type arguments, so the bare handle is the
    single-parameter `Source<T>` and a policy-carrying source keeps its
    `MergePolicy` at runtime via `MergeCell` (Merge.kt). `Cell ≡ Source<T>` under
    keep-latest holds by construction.
  - Effect reruns after any tracked dependency invalidates; cleanup closure runs
    before each rerun and on dispose.
  - `batch` coalesces invalidations into one effect flush.
  - Tracking stack auto-discovers dependencies; cycles are detected (throws).
  - The two handles are distinct value classes over a shared node table (like
    lazily-rs), so the arena still discriminates a recycled stale handle by kind.
    `Cell<T>` is a single-parameter **read** abstraction over the two — one type
    for `Context.get` (avoids a value-class overload clash) and heterogeneous
    readers; it carries no write surface. Deprecated aliases: `SourceCell` =
    `Source`, `FormulaCell` = `Computed`, `CellHandle`/`SlotHandle`,
    `EffectHandle` = `Effect`; constructor aliases `formula`/`slot` → `computed`,
    `.drive`/`.undrive`/`.isDriven` → `.eager`/`.lazy`/`.isEager`. The keyed
    collections followed the same rename: `CellMap` = `SourceMap`, `SlotMap` =
    `ComputedMap`, `CellTree` = `SourceTree`, plus the `ThreadSafe*`/`Async*`
    flavors, all kept as deprecated typealiases. `EntryKind` followed too —
    `EntryKind.Cell` = `EntryKind.Source`, `EntryKind.Slot` = `EntryKind.Computed`
    — but enum *entries* cannot be typealiased, so the old spellings are deprecated
    companion properties instead. Only the entry names changed: the serialized tags
    stay `"cell"` / `"slot"`, pinned by `EntryKind.wireName` rather than Kotlin's
    default `.name` encoding, because nine binding runners read that wire data.
    `Slot` as a *storage* identifier (the slot state machine) is untouched (§5.0).
  - **Disposal + teardown scopes** (`#lzspecedgeindex`, `Disposal.kt`). Handles
    are copyable ids, not owners, so nothing is reclaimed by dropping one: the
    arena and the reverse edge set hold strong references, and a long-lived
    source's dependent list grows without bound under subscribe/unsubscribe
    churn. Teardown is therefore explicit, and identical across all three
    contexts:
    - `disposeNode`/`disposeSlot`/`disposeCell`/`disposeEffect` — idempotent,
      detach both edge directions, mark the surviving dependent cone dirty
      *without scheduling its effects* (disposal is not a publish), and recycle
      the id. A disposed node reads as `DisposedNodeException`. A handle whose
      recycled id now holds another kind is a no-op: the kind is read from the
      arena, never remembered by the caller. The `AsyncContext` ones, and its
      `dispose()`, finish also when their caller is cancelled, and then throw the
      cancellation.
    - `ctx.scope()` → `TeardownScope` / `ThreadSafeTeardownScope` /
      `AsyncTeardownScope`, with `adopt`, per-kind factories, `disarm`, and
      `end`. Members tear down in **reverse creation order** — graph state is
      order-independent but effect cleanups are side effects. Scoping bounds
      lifetime, never visibility.
    - Ending is a statement, not a destructor: Kotlin has no `Drop` and
      GC-timed finalization would reintroduce the leak non-deterministically.
      The sync scopes are `AutoCloseable`, so `ctx.scope().use { }` is the
      lexical form; `AsyncTeardownScope.end()` suspends (it awaits cancellation
      of in-flight work), so `use` cannot apply and `AsyncContext.withScope { }`
      is the bracket instead, and it finishes also when its coroutine is
      cancelled.
    - `dependentCount`/`dependencyCount`/`isDisposed` over the sealed
      `GraphNode`/`ThreadSafeGraphNode`/`AsyncGraphNode` markers: **counts,
      never collections**, so graph shape is assertable with no path to the
      internals and no storage strategy pinned by the contract.
    - `AsyncContext.settle()` awaits effect quiescence — async effect reruns are
      executor-scheduled by contract, so any assertion about whether an effect
      ran is otherwise a race.
- `StateMachine.kt` — `StateMachine<S, E>`: a reactive FSM backed by a `Cell`
  (the native counterpart of lazily-rs/py/zig). `send`/`state`/`onTransition`/
  `stateIs`. Pure transition `(S, E) -> S?`; `null` rejects (guard); equal
  self-transition suppressed by the cell's `==` guard.
- `StateChart.kt` — `ChartDef` + reactive `StateChart`: the full Harel/SCXML
  chart (compute, never a wire kind), the native counterpart of
  `lazily-formal/LazilyFormal/StateChart.lean` and `lazily-rs/src/statechart.rs`.
  The active configuration lives in a `Cell`; `send` is deterministic by
  construction (a total function of chart + configuration + history + guards +
  event). Implemented subset: compound states, orthogonal (parallel) regions,
  shallow + deep history (record-on-exit / restore-on-enter), entry/exit/
  transition actions (exit innermost-first → transition → entry outermost-first),
  named guards (fail-closed), external + internal transitions. `run` actions
  and `{"expr": …}` context guards are rejected explicitly per the spec's
  implementation-status note; `final` states are accepted as leaves (completion/
  `done` events not raised — the deferred slice the spec permits). Conformance fixtures are read
  from the canonical sibling `../lazily-spec/conformance/statechart/` and
  replayed by `StateChartConformanceTest`. The workflow state-projection IPC
  fixtures (`../lazily-spec/conformance/agent-doc/`) are replayed by
  `AgentDocStateConformanceTest`, validating the pinned `type_tag` vocabulary and
  decoded payload phases.

### Wire types + projection consumer
- `Ipc.kt` — native lazily-spec IPC wire types (`Snapshot`, `Delta`, `DeltaOp`,
  `IpcMessage`, `PeerPermissions`, optional wire-stable `NodeKey` `key` field,
  and the multi-writer `CrdtSync` plane: `WireStamp`/`CrdtOp`/`CrdtSync` +
  `IpcMessage.CrdtSyncMessage`), kotlinx-serialization-free hand-rolled JSON
  that is byte-compatible with lazily-rs.
- `MsgpackCodec.kt` — the `msgpack` frame codec (`#lzmsgpackseven`), the
  cross-language binary default protocol.md § Frame codecs makes MUST-level. A
  dependency-free packer/unpacker over the subset an `IpcMessage` needs (nil /
  bool / int / str / array / map) plus `IpcMessage.encodeMsgpack()` /
  `IpcMessage.decodeMsgpack()`. It serializes the `json` codec's OWN value tree
  rather than transcribing the shape a second time, so the externally-tagged
  envelope (`{"Snapshot": …}`, never an integer discriminator), the named-field
  maps keyed by the `json` field names (never positional arrays), and both
  `NodeKey` rules (`NodeSnapshot`/`NodeAdd` omit an absent key, `CrdtOp` always
  writes it — `null` when unset) are identical by construction. Byte payloads
  are arrays of integers, and msgpack `bin` is REJECTED on decode — the
  reference encoder (`rmp_serde` on `Vec<u8>`) neither emits nor accepts it, so
  tolerating it would be a private dialect wearing the `msgpack` token. Not
  byte-canonical: map key order is encoder-defined, so conformance is
  `decode(encode(m)) == m`. Replayed by `CodecConformanceTest.kt` against
  `conformance/codec/frame_roundtrip_msgpack.json`, which also decodes the
  produced bytes schema-lessly and pins the sorted encoded field names — the
  only way to see the named-field rule, since a positional encoder round-trips
  every value correctly and is still non-conforming.
- `ReliableSync.kt` — reliable sync (`#lzsync`, counterpart of
  `lazily-rs::reliable_sync`): the pure-protocol `ResyncCoordinator` (gap → resync
  decision table), at-least-once `DurableOutbox`, and
  `OrSet`/`WireLwwRegister` liveness cells; plus the full-duplex `SyncDriver` loop
  (`#sync-driver`) over the `IpcSink`/`IpcSource` transport seam
  (`#lzsync-transport-seam`) — append-before-send, retain-and-stall on sink
  failure, resync-on-reconnect replay, and receiver-cursor advertisement, driven
  by host-injected `Clock`/`SnapshotProvider`. `SyncDriverTest` mirrors the Rust
  SimWorld loop-shape tests.
- `Outbox.kt` + `outbox/Outbox.kt` — storage-independent durable outbox
  (`#lzdurableoutbox`): the five-operation ordered-byte `OutboxStore`, one shared
  `Outbox<S>` append/ack/prune/replay protocol, `InMemoryStore`, and the
  application-owned Room boundary (`RoomOutboxDao` / `RoomStore`).
- `ShmBlobArena.kt` — in-process host for the shared-memory blob plane
  (counterpart of `lazily-rs::ShmBlobArena`): 40-byte LZSH header + FNV-1a-64,
  byte-compatible across rs/py/zig/kt (pinned by `arena_blob.json`).
- `AsyncContext.kt` — async reactive graph (counterpart of
  `lazily-rs::AsyncContext`, `lazily-spec/docs/async.md`): the
  `Empty`/`Computing`/`Resolved`/`Error` slot state machine with revision-based
  stale discard, in-flight dedup, the five-point cancellation contract,
  compute-context dependency tracking (registered before each awaited read),
  serialized executor-scheduled async effects (`effect_async`/`signal_async`),
  and synchronous `batch`. Coroutine-backed (`kotlinx.coroutines`).
- `ThreadSafeContext.kt` — lock-backed thread-safe reactive graph (counterpart
  of `lazily-rs::ThreadSafeContext`, the spec's `thread_safe = host` layer): a
  single `ReentrantLock` serializes every graph mutation/read so observers fire
  synchronously within the invalidating `set`/`batch` preserving glitch-free
  pull-based ordering (JVM monitor happens-before = Rust `Send + Sync`);
  clonable value-class handles; per-thread (`ThreadLocal`) dependency tracking;
  reentrant callbacks; atomic cross-thread `batch`. `ThreadSafeStateMachine.kt`
  mirrors `StateMachine` over it (flat FSM safe from any sharing thread).
- `ReactiveMap.kt` — the unified keyed reactive collection layer (`#reactivemap`,
  counterpart of `lazily-rs::ReactiveMap<K, V, H>`): the `ReactiveMap` present-set
  interface + `EntryKind` handle-kind axis, plus the `ComputedMap` derived-slot
  specialization. `ComputedMap.getOrInsertWith` mints a slot on first access (lazy
  materialization); `ComputedMap.materializeAll` pre-mints the keyset (eager). No
  eager/lazy mode flag. Laws: eager/lazy contract, observational transparency,
  present-set monotonicity (proved in `lazily-formal` `Materialization`).
- `ThreadSafeMap.kt` — the `Send + Sync` flavor (`#reactivemap`, counterpart of
  `lazily-rs::ThreadSafeSourceMap`/`ThreadSafeComputedMap`): `ThreadSafeSourceMap`
  (input cells) and `ThreadSafeComputedMap` (derived slots) over `ThreadSafeContext`
  with a `ReentrantLock`-guarded present set, so a keyed map can live in a
  cross-thread owner. Adds **materialization confluence** (order-independent
  present set + observed values; `materialize_present_comm`/
  `materialize_observe_comm`). Replayed by `ThreadSafeMapConformanceTest`.
- `AsyncMap.kt` — the `AsyncContext` flavor (`#reactivemap`, counterpart of
  `lazily-rs::AsyncSourceMap`/`AsyncComputedMap`): `AsyncSourceMap` (input cells) and
  `AsyncComputedMap` (derived slots). Derived slots resolve asynchronously so
  `AsyncComputedMap.observe` returns a nullable `V?` (`null` while pending) and
  `observeAsync` drives resolution — the **eventual-transparency** law (proved in
  `lazily-formal` `AsyncMaterialization`). Replayed by `AsyncMapConformanceTest`.
- `StateGraphMirror.kt` — pure native mirror that applies `snapshot`/`delta`.
- `StateProjectionClient.kt` / `StateProjectionBridgeSupport.kt` — agent-doc
  state-projection consumers.
- `LazilyFFI.kt` — JNA bindings to the agent-doc binary's C-ABI projection
  surface. This is an **optional transport** for consuming authoritative
  projections from the Rust binary; it is independent of the reactive core. A
  state chart or other compute runs natively — never via this FFI channel.
- `Collections.kt` — native keyed cell collections layer (`SourceMap` input-cell
  specialization, `SourceTree` ordered keyed tree, move-minimized LIS `reconcile`):
  a composition of cells (not a new cell kind) with independent value /
  set-membership / order reactivity, stable handles, and atomic move.
  Conformance fixtures in `conformance/collections/` (loaded from the sibling
  `lazily-spec` submodule) are replayed by `CollectionsConformanceTest`.
- `Crdt.kt` — distributed CRDT cell plane **runtime** (`#lzcrdtplane5b`): the
  `merge: crdt` ingress mechanism — HLC `CrdtClock`, per-peer `StampFrontier`,
  causal-stability watermark, GC contract, LWW / MV / PN-counter registers, and
  `ReplicatedCell` ingress into a reactive root cell (idempotent / commutative /
  associative merge; local edits mint `CrdtOp`s, remote ops merge and feed the
  converged value as an ordinary equality-guarded cell update).
- `LazilyFfiBoundary.kt` — lazily-kt's **own** C-ABI FFI host boundary
  (`LazilyFfiBytes` / `LazilyFfiStatus` / `LazilyFfiMessageKind` incl.
  `CrdtSync = 3`, decode→`IpcMessage`→canonical JSON re-encode, panic-guarded).
  The JVM channel is conformance-tested; the `extern "C"` symbols
  (`src/main/resources/native/lazily_ffi.h`) export via a Graal native-image
  build or the JNI shim. lazily-kt declares the `ffi = host` capability.
- `SeqCrdt.kt` — move-aware mergeable ordered sequence CRDT (`#lzseqcrdt`):
  per-element independent LWW registers (value, fractional-index position,
  tombstone); a move is a single LWW reassign (not delete+reinsert), so
  concurrent moves converge without duplication. Caller-driven HLC.
- `TextCrdt.kt` — Fugue/RGA character CRDT (`#lztextcrdt`) for concurrent
  free-text edits: OpId + left-origin tree, deterministic order, sticky
  tombstones, causally-stable GC. Delta sync (`#lztextsync`):
  `versionVector` / `deltaSince` / `applyDelta` — a whole-state snapshot is
  `deltaSince({})`, and `applyDelta`-ing it rebuilds a mergeable replica
  (OpIds preserved), pinned by the `textcrdt_delta_sync.json` fixture. It
  implements the `CrdtTree` lossless-document contract (`CrdtTree.kt`), replayed
  with the canonical `conformance/crdt-tree/algebra.json` fixture.
- `SemTree.kt` — memoized semantic tree over a `SourceTree` (`#lzsemtree`): one
  memo slot per node; an edit recomputes only the ancestor chain and the memo
  guard stops propagation when the fold is unchanged.
- `StableId.kt` — manufactured identity for markdown text (`#lzstableid`):
  anchors, normalized content hashes, word-LCS similarity alignment,
  `assignStable_keys` flow through edits.
- `Queue.kt` — `QueueCell` (SPSC reactive FIFO + MPSC-via-`batch()` usage rule)
  + `QueueStorage` adapter interface + `VecDequeStorage` default backend
  (`#lzqueue`). Reader-kind invalidation (head/len/is_empty/is_full/closed);
  bounded reactive backpressure via `is_full`; closure lifecycle (drain /
  Closed-distinct-from-Empty / idempotent+terminal). The shell / storage split
  keeps the reactive shell storage-agnostic; the `==` guard on `set`
  implements reader-kind independence for free. Conformance fixtures in
  `conformance/collections/` (`queuecell_*.json`, loaded from the sibling
  `lazily-spec` submodule) are replayed by `QueueCellConformanceTest`.
- `QueueFlavors.kt` / `TopicFlavors.kt` / `WorkQueueFlavors.kt` — the
  `ThreadSafeContext` and `AsyncContext` queue-family flavors. Every flavor owns
  its reader-kind computeds on its own graph and clears all changed roots
  atomically after releasing the storage lock. `QueueFamilyConformanceTest`
  replays all eleven canonical fixtures against all three flavors with an exact
  capability ledger and positive replay counts.
- `IngressCore.kt` — the graph-agnostic admission algebra behind every ingress
  flavor (`#designimplementtransport`), the same split `topic_core` makes for the
  broadcast family. Keyed lifecycle scopes (Opening/Live/Suspended/Closed), a
  **normative** admission order (lifecycle → generation fence → freshness →
  handoff → dedupe → ordering → backpressure → merge), a bounded reorder buffer, a
  coalescing hot window under a runtime `MergePolicy`, and a bounded three-channel
  receipt log with eviction-stable offsets. **Reactivity is deliberately
  excluded** — every mutator returns `IngressChange`, the set of dirtied reader
  kinds, and each shell clears exactly that set on its own graph. Also carries the
  `IngressTransport` seam and `InProcIngress`: the core never touches a transport,
  so a WebSocket frame, an RPC response, and a polled page are the same input once
  decoded. Freshness enters through an explicit `tick(now)`, so staleness
  transitions are deterministic and fixture-replayable. Two orderings are
  load-bearing and have named tests: the fence outranks dedupe (else a zombie
  producer reads as a duplicate) and freshness outranks ordering (else an expired
  envelope takes a reorder slot). Backpressure reuses the relay `Overflow` policy,
  validated against `MergePolicy.conflates` at construction exactly as `RelayCell`
  does; `Block` refuses **without** advancing the watermark, and a drain is an
  egress that never moves it.
- `Ingress.kt` / `IngressFlavors.kt` — the three flavor shells (`IngressCell` /
  `ThreadSafeIngressCell` / `AsyncIngressCell`). Four reader kinds per keyed scope
  (`value` / `readiness` / `authority` / `retry`) plus three receipt readers and a
  derived `IngressSchedule`; readiness, authority, and retry are **derives, not
  refresh calls**, and there is **no observer registry** anywhere (anything
  surviving an invalidation would not be a graph edge). Both concurrent shells run
  invalidation **outside** the core lock and fan out through one
  `invalidateSlots`, so one admission is one frontier walk and a generation handoff
  is never visible as "new value, old authority". The async flavor uses
  `AsyncContext.computed` (sync compute, async graph) because **admission is not
  async-coloured** — the decision is a function of the fence, the watermark, the
  reorder buffer, and the observed clock, so there is nothing to await and no
  `settle` step in the primitive. Nullable readers project `IngressReading<V>`
  because the Kotlin kernel's `Computed<T : Any>` cannot carry `null`.
  `IngressFamilyConformanceTest` replays all seven canonical
  `conformance/ingress/*.json` fixtures against all three flavors with `invalidates`
  asserted per reader kind in **both** directions, positive replayed-step counts,
  and a filesystem-enforced three-row ledger. Spec:
  `lazily-spec/docs/transport-ingress.md`.
- `WorkQueue.kt` — `WorkQueueCell` competing-consumer local authority
  (`#lzworkqueue`): exclusive FIFO leases, stable item/fresh delivery ids,
  worker-owned ack/nack, strict timeout redelivery, bounded attempts + DLQ,
  and independent reactive lifecycle reader kinds. `WorkQueueConformanceTest`
  replays the canonical `workqueue_*.json` fixtures.
- The five CRDT/semantic collection fixtures (`seqcrdt_convergence`,
  `textcrdt_convergence`, `textcrdt_delta_sync`, `semtree_incremental`,
  `stableid_alignment`) are replayed by `CollectionsCrdtConformanceTest`;
  together with `CollectionsConformanceTest` they cover all eight
  `conformance/collections/` fixtures (plus the five `queuecell_*.json`
  fixtures replayed by `QueueCellConformanceTest`).
- `Merge.kt` — RelayCell Phase 1 (`#relaycell`): the `MergePolicy` merge algebra
  (associative `⊕`, `commutative`/`idempotent`/`conflates` flags), policies
  (`keepLatest`/`sum`/`max`/`setUnion`/`rawFifo`), `MergeCell<T>` (`SourceCell ≡
  MergeCell(KeepLatest)`, backed by a `SourceCell` so it inherits the
  store-guard) — the value-level home of the merge policy, since the kernel's
  `Source<M>` marker is phantom. The former `Reactive<T>`/`Source<T>` interfaces
  are deleted (the read genus is the concrete `Cell` type; writes are
  kind-restricted). Law-tests + `mergecell_algebra.json` fixture replay in
  `MergeTest`.
- `Relay.kt` — RelayCell Phases 2–6 (`#relaycell`): the in-proc `RelayCell<T>`
  conflating relay (hot head + reactive `BackpressurePolicy` cells + `Overflow`
  Block/DropNewest/DropOldest/Conflate/Spill + demand-driven `depth`/`isFull`/
  `isEmpty` slots; construction rejects Conflate for `rawFifo`); `SpillStore<T>`
  paged durable tail (`SpillMode`, `reconstruct`=spill_lossless,
  `replayUnacked`=idempotent); `RelayTransport<T>` seam (`InProcTransport`/
  `FramedTransport`); `Outbox<T>`/`Inbox<T>` role facades; and the Phase-6
  policies (`RatePolicy`/`WindowPolicy`/`ExpiryPolicy`/`PriorityStorage<T>`/
  `KeyedRelay<K,T>`). Logical-clock time for determinism. Spike in `RelayTest`.

### Benchmarks
- `Benchmarks.kt` — reactive-core microbenchmark harness (parity with lazily-rs
  `benches/context.rs`): cached reads, cold first get, dependency fan-out,
  set-cell invalidation, memo equality suppression, effect flushing, batch
  storms, typed cache reads, and thread-safe contention. Wall-clock with a JIT
  warmup phase; mirrors the lazily-py `Benchmark`/`BenchmarkResult`/`timeOp`
  shape.
- `ScaleBench.kt` — spreadsheet-scale bench (parity with lazily-rs
  `benches/scale.rs`): `build` / `cold_full_recalc` / `viewport_recalc` /
  `full_recalc_invalidate_all` on a graph of up to 1,000,000 cells. Run with
  `make benchmark-scale`; override `N` via `LAZILY_SCALE_N`.
- `BENCHMARKS.md` — captured results + reproduction notes.

## Commands

```bash
make check   # == ./gradlew test + test-lean-formal + test-lazily-formal
make test    # ./gradlew test (Kotlin suite only)
make benchmark        # reactive-core micro-bench (parity with context.rs)
make benchmark-scale  # spreadsheet-scale bench, default N=1,000,000 (scale.rs)
make test-lean-formal   # build lazily-spec/formal/lean (IPC state-plane proofs)
make test-lazily-formal # build lazily-formal (state-chart + reactive + collection formal model)
```

`make check` builds the two sibling Lean formal models lazily-kt is bound to
(`lazily-spec/formal/lean` and `lazily-formal`), mirroring the lazily-rs
conformance gate. They default to `../lazily-spec/formal/lean` and
`../lazily-formal` and can be redirected via `LEAN_SPEC_DIR` / `LEAN_FORMAL_DIR`.

### The unbound-block ledger is size-pinned, exactly

`scripts/check-conformance-coverage.sh` reconciles the assertion-block sites the
suite OPENS against the ones a tracker BINDS, and excuses the difference one line
at a time in `scripts/conformance-unbound-blocks.txt` (537 sites: 512
`bind-pending`, 25 derived `unreachable`). Both stale directions are enforced,
but agreement alone has a hole: a commit that detaches N binds and writes the N
matching excuses satisfies every set comparison, and the magnitude rung misses it
too because those sites are still declared, merely no longer bound.

`EXPECTED_LEDGERED_BLOCKS` closes it by comparing the ledger's SIZE against a
committed constant, which such a commit does not also get to rewrite. That
independence is the whole value, and it is an EXACT equality
(`#lzledgerratchet`), not a ceiling:

- **Growth fails** — an excuse was added. Bind the block. Raising the pin is
  legitimate only for a genuinely unbindable one, in the `unreachable` class,
  with a reason, in the same commit.
- **Shrink fails too** — sites were migrated and the pin was not lowered with
  them. Lower it in the migrating commit.

The shrink half is load-bearing, not bookkeeping. A one-sided `size > pin` bound
refuses the detach-plus-excuse attack only while slack is zero, so it starts at
zero slack and accumulates one step of slack per unrecorded migration,
converging on exactly the slack floor this ladder was built to replace. An
equality has no slack by construction and cannot drift quietly, because a stale
pin FAILS. That is why a number here is not the defect lazily-rs refuses in
`#lzrsbindpending`: the defect was never "a number exists", it was "a number with
slack", and a number that fails when stale is a ratchet rather than drift.

A per-class count of `bind-pending` is deliberately absent — with the set
equality holding it could only restate that equality. The whole-ledger size pin
is the independent measurement, and it covers both classes, where a per-class
count reached only the reachable ones. An empty or malformed
`EXPECTED_LEDGERED_BLOCKS` fails closed rather than reverting to the default,
because a pin an exported typo can switch off is not pinned.

## Related Projects

- `lazily-spec` — canonical wire protocol + state-chart conformance fixtures.
- `lazily-formal` — Lean 4 formal model (Primitive, flat `StateMachine`, full
  Harel `StateChart`) — the executable reference behind the chart fixtures.
- `lazily-rs` / `lazily-py` / `lazily-zig` — sibling reactive cores.

<!-- tsift:code-navigation v=0.1.80 -->
## Code Navigation

Run `tsift status` at session start from the owning repo root. If the task or file lives under a git submodule (for example `src/tsift/...`), switch to that submodule root first so the harness loads the narrower local instructions and repo state instead of the superproject root. If status prints a `run:` recommendation for stale or missing tsift state, run `tsift status --fix` before relying on tsift results; when the harness cannot perform write commands, ask the user to run the printed command instead.

Prefer tsift envelopes over raw reads:
- `tsift --envelope search <query>` instead of `grep`/`rg`
- `tsift --envelope source-read <file>` / `tsift --envelope symbol-read <symbol>` instead of `cat`/`head`
- `tsift --envelope explain <symbol>` and `tsift graph <symbol> --callers` / `--callees` for call graphs
- `tsift diff-digest [path]` instead of `git diff`, `git show`, or patch-style `git log`
- `tsift --envelope session-review <path>` / `tsift --envelope context-pack <path>` instead of replaying long session docs, transcripts, or runtime logs
- `tsift --envelope digest-runner --kind test|log --path . --shell-command '<command>'` instead of raw test/build output

Command detail lives in [`runbooks/code-navigation.md`](runbooks/code-navigation.md) — budgets, `tsift workflow search`, `report.scale_guard` handling, the harness rewrite path for `PreToolUse`-less harnesses, and Codex/OpenCode integration. `tsift init` writes and versions that runbook alongside this block, so it is present in every initialized checkout; read it before broad exploration instead of expanding this block. A repository that also ships a current `.claude/skills/tsift/SKILL.md` should use that skill as the deeper source.

For local verification, run `make check` before committing. After local changes, check the latest GitHub Actions CI run with `gh run list --workflow CI --limit 1` and fix any failing tests before calling the work complete.

Only read full source files when tsift results are insufficient.
<!-- /tsift:code-navigation -->
