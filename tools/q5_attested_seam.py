"""Measure a single-contributor Q5 seam on deterministic synthetic PCM; host only."""

import json
from dataclasses import dataclass
from math import pi, sin, sqrt
from typing import Sequence


RATE = 48_000
HOP = 720
SEARCH_RADIUS = 24
MAX_CONTEXT_ERROR_FS = 0.04
MAX_EXTRA_JUMP_FS = 0.02


@dataclass(frozen=True)
class Marker:
    label: str
    frame: int


@dataclass(frozen=True)
class Fixture:
    name: str
    samples: tuple[float, ...]
    markers: tuple[Marker, ...]


@dataclass(frozen=True)
class Cut:
    start: int
    end: int
    jump: float
    excess_jump: float
    context_error: float


@dataclass(frozen=True)
class Render:
    samples: tuple[float, ...]
    cuts: tuple[Cut, ...]
    attempted: int
    rejected: int
    longest_rejection_run: int


def choose_seam(samples: Sequence[float], start: int, skip: int) -> Cut | None:
    """Check at most 49 offsets with the same lookahead as one output hop."""
    if not 1 <= skip <= HOP // 10 or start < 0 or start + HOP + skip > len(samples):
        raise ValueError("seam needs a complete bounded hop")
    best = None
    for offset in range(HOP // 2 - SEARCH_RADIUS, HOP // 2 + SEARCH_RADIUS + 1):
        left = start + offset
        right = left + skip
        jump = abs(samples[right] - samples[left - 1])
        original_jump = abs(samples[left] - samples[left - 1])
        excess = max(0.0, jump - original_jump)
        if excess > MAX_EXTRA_JUMP_FS:
            continue
        # Compare the entire omitted interval to both flanks, not just the seam endpoints.
        error = max(max(abs(samples[i] - samples[i - skip]), abs(samples[i] - samples[i + skip]))
                    for i in range(left, right))
        if error <= MAX_CONTEXT_ERROR_FS and (best is None or
                (error, excess, left) < (best.context_error, best.excess_jump, best.start)):
            best = Cut(left, right, jump, excess, error)
    return best


def render(samples: Sequence[float], extra_percent: int) -> Render:
    if extra_percent not in (3, 10):
        raise ValueError("only the Q5 +3% and +10% endpoints are modeled")
    output = []
    cuts = []
    cursor = fraction = attempted = rejected = run = longest = 0
    while cursor < len(samples):
        skip, remainder = divmod(HOP * extra_percent + fraction, 100)
        if cursor + HOP + skip > len(samples):
            output.extend(samples[cursor:])
            break
        attempted += 1
        fraction = remainder
        cut = choose_seam(samples, cursor, skip)
        if cut is None:
            rejected += 1
            run += 1
            longest = max(longest, run)
            output.extend(samples[cursor:cursor + HOP])
            cursor += HOP
        else:
            run = 0
            cuts.append(cut)
            output.extend(samples[cursor:cut.start])
            output.extend(samples[cut.end:cursor + HOP + skip])
            cursor += HOP + skip
    return Render(tuple(output), tuple(cuts), attempted, rejected, longest)


def analyze(fixture: Fixture, extra_percent: int) -> dict:
    result = render(fixture.samples, extra_percent)
    removed = sum(cut.end - cut.start for cut in result.cuts)
    markers = []
    for marker in fixture.markers:
        omitted_before = 0
        for cut in result.cuts:
            if marker.frame < cut.start:
                break
            if marker.frame < cut.end:
                omitted_before = None
                break
            omitted_before += cut.end - cut.start
        markers.append({
            "label": marker.label,
            "source_frame": marker.frame,
            "output_frame": None if omitted_before is None else marker.frame - omitted_before,
        })
    return {
        "fixture": fixture.name,
        "requested_extra_percent": extra_percent,
        "input_frames": len(fixture.samples),
        "output_frames": len(result.samples),
        "attempted_seams": result.attempted,
        "accepted_seams": len(result.cuts),
        "rejected_seams": result.rejected,
        "longest_rejection_run": result.longest_rejection_run,
        "omitted_frames": removed,
        "omitted_ms": removed * 1000 / RATE,
        "drain_ms_per_second_of_output": removed * 1000 / len(result.samples) if result.samples else 0,
        "seam_jump_peak_fs": max((cut.jump for cut in result.cuts), default=None),
        "seam_excess_jump_peak_fs": max((cut.excess_jump for cut in result.cuts), default=None),
        "seam_context_error_rms_fs": (
            sqrt(sum(cut.context_error ** 2 for cut in result.cuts) / len(result.cuts)) if result.cuts else None
        ),
        "omitted_marker_count": sum(marker["output_frame"] is None for marker in markers),
        "markers": markers,
    }


def fixtures() -> tuple[Fixture, ...]:
    probe = tuple(Marker(f"probe-{frame}", frame) for frame in range(401, RATE, 487))
    transients = tuple(Marker(f"burst-{frame}", frame) for frame in (340, 355, 370, 385)) + (
        Marker("opposite-impulse", 8000), Marker("late-impulse", 28100),
    )
    impulses = dict(zip((marker.frame for marker in transients), (0.8, 0.8, 0.8, 0.8, -0.8, 0.9)))

    def speech_like(i: int) -> float:
        t = i / RATE
        syllable = max(0.0, sin(2 * pi * 5 * t)) ** 2
        phase = 2 * pi * (120 * t + 25 * t * t)
        voiced = 0.35 * sin(phase) + 0.17 * sin(3 * phase) + 0.08 * sin(9 * phase)
        noise = (((i * 1103515245 + 12345) >> 16) & 32767) / 16384 - 1
        return syllable * voiced + (1 - syllable) * (0.025 * noise if (i // 1200) % 4 == 2 else 0)

    return (
        Fixture("periodic-2khz", tuple(0.55 * sin(2 * pi * (i % 24) / 24) for i in range(RATE)), probe),
        Fixture("low-tone-220hz", tuple(0.55 * sin(2 * pi * 220 * i / RATE) for i in range(RATE)), probe),
        Fixture("isolated-transients", tuple(impulses.get(i, 0.0) for i in range(RATE)), transients + probe),
        Fixture("speech-like", tuple(speech_like(i) for i in range(RATE)), probe),
    )


if __name__ == "__main__":
    print(json.dumps({
        "sample_rate_hz": RATE,
        "hop_frames": HOP,
        "search_radius_frames": SEARCH_RADIUS,
        "experimental_thresholds_fs": {"context_peak_error": MAX_CONTEXT_ERROR_FS,
                                       "extra_jump": MAX_EXTRA_JUMP_FS},
        "rows": [analyze(fixture, rate) for fixture in fixtures() for rate in (3, 10)],
    }, indent=2, allow_nan=False))
