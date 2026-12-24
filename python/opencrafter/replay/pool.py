"""Multi-worker prefetch queue orchestration and CPU/RAM worker sizing heuristics."""

from __future__ import annotations

import os
import queue
import threading
from typing import Any, Callable, Iterator, Mapping, Sequence, TypeVar

__all__ = [
    "available_ram_gib",
    "default_worker_count",
    "effective_jvm_max_heap",
    "effective_jvm_threads",
    "effective_render_threads",
    "run_worker_pool",
]

T = TypeVar("T")


def available_ram_gib() -> float:
    """Returns currently available system memory in GiB (Linux ``/proc/meminfo``, fallback 64 GiB)."""
    try:
        with open("/proc/meminfo", "r", encoding="utf-8") as handle:
            for line in handle:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) / (1024 * 1024)
    except OSError:
        pass
    return 64.0


def default_worker_count(device_kind: str) -> int:
    """Chooses a balanced concurrent Minecraft worker count for the host CPU/RAM and device kind."""
    cpus = os.cpu_count() or 4
    ram_cap = max(1, int(available_ram_gib() // 3.5))
    if device_kind == "cpu":
        # Empirically optimal on 32t Ryzen 9 9950X: cpus//4 workers x 4 llvmpipe threads matches
        # 16-worker sustained throughput (~50 fps with flow) at 42% faster startup and half the RAM.
        return max(1, min(12, cpus // 4, ram_cap))
    if device_kind == "integrated":
        # Empirically optimal across Ryzen 5 9600X (12t -> 3w, ~76 fps) and Ryzen 9 9950X
        # (32t -> 8w, ~41 fps with Iris shaders / 89-105 fps Sodium no-shaders).
        return max(1, min(8, cpus // 4, ram_cap))
    return max(1, min(8, cpus // 3, ram_cap))


def effective_jvm_threads(configured: int | None) -> int | None:
    """Computes ``-XX:ActiveProcessorCount`` to avoid GC/chunk-worker oversubscription."""
    if configured is not None:
        return configured
    cpus = os.cpu_count() or 4
    # Keep ActiveProcessorCount >= 4 (when >= 4 CPUs exist) so Minecraft's Util.backgroundExecutor
    # never collapses to 1 thread and starves/deadlocks modded resource reload.
    if cpus >= 4:
        return 4
    return None


def effective_jvm_max_heap(configured: str | None, pool_workers: int) -> str:
    """Chooses per-worker JVM heap size scaled for ``pool_workers`` concurrent workers."""
    if configured is not None:
        return configured
    return "3g" if pool_workers >= 4 else "4g"


def effective_render_threads(
    device: Mapping[str, Any],
    configured: int | None,
    pool_workers: int,
) -> int | None:
    """Computes ``LP_NUM_THREADS`` for software llvmpipe rendering across ``pool_workers``."""
    if device.get("kind") != "cpu":
        return None
    if configured is not None:
        return configured
    cpus = os.cpu_count() or 4
    # Matching total llvmpipe threads to ~cpus avoids 32xN thread contention.
    return max(2, min(8, cpus // max(1, pool_workers)))


def run_worker_pool(
    items: Sequence[T],
    *,
    effective_workers: int,
    prefetch_size: int | None,
    worker_iter_fn: Callable[[int, list[T], threading.Event], Iterator[Any]],
    on_stop: Callable[[], None] | None = None,
) -> Iterator[Any]:
    """Shards ``items`` across ``effective_workers`` background threads and yields prefetched outputs."""
    num_workers = min(effective_workers, len(items))
    if num_workers <= 0:
        return
    queue_size = prefetch_size if prefetch_size is not None else max(16, num_workers * 4)
    out_queue: queue.Queue[tuple[str, Any]] = queue.Queue(maxsize=queue_size)
    stop_event = threading.Event()
    threads: list[threading.Thread] = []

    def run_worker(wid: int, shard_items: list[T]) -> None:
        try:
            for sample in worker_iter_fn(wid, shard_items, stop_event):
                while not stop_event.is_set():
                    try:
                        out_queue.put(("item", sample), timeout=0.1)
                        break
                    except queue.Full:
                        continue
                if stop_event.is_set():
                    break
        except BaseException as exc:
            while not stop_event.is_set():
                try:
                    out_queue.put(("error", exc), timeout=0.1)
                    break
                except queue.Full:
                    continue
        finally:
            while not stop_event.is_set():
                try:
                    out_queue.put(("done", wid), timeout=0.1)
                    break
                except queue.Full:
                    continue
            else:
                try:
                    out_queue.put_nowait(("done", wid))
                except queue.Full:
                    pass

    for wid in range(num_workers):
        shard_items = list(items[wid::num_workers])
        thread = threading.Thread(
            target=run_worker,
            args=(wid, shard_items),
            name=f"opencrafter-replay-{wid}",
            daemon=True,
        )
        thread.start()
        threads.append(thread)

    remaining = num_workers
    try:
        while remaining > 0:
            kind, payload = out_queue.get()
            if kind == "item":
                yield payload
            elif kind == "error":
                stop_event.set()
                raise payload
            elif kind == "done":
                remaining -= 1
    finally:
        stop_event.set()
        if on_stop is not None:
            try:
                on_stop()
            except Exception:  # noqa: BLE001
                pass
        # Drain any items blocking worker put() calls so threads exit promptly.
        for thread in threads:
            while thread.is_alive():
                try:
                    out_queue.get_nowait()
                except queue.Empty:
                    thread.join(timeout=0.05)
