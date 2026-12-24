"""Original intro stings for the app, synthesized from plain waveforms.

    python3 sound.py ember out.wav   # matches intro.html (CRT line, warm chord, shimmer)
    python3 sound.py pixel out.wav   # matches intro-pixel.html (mosaic blips, coin chime, typing)

3.5 s, 48 kHz stereo, peak about -3 dBFS, quiet enough to sit under a phone's
media volume. No samples or recordings are used.
"""
import sys, wave
import numpy as np

SR, DUR = 48000, 3.5
N = int(SR * DUR)
t = np.arange(N) / SR
rng = np.random.default_rng(7)


def env(start, attack, hold, release):
    """Linear attack, hold, exponential release envelope starting at `start` s."""
    e = np.zeros(N)
    a0, a1 = int(start * SR), int((start + attack) * SR)
    h1 = int((start + attack + hold) * SR)
    e[a0:a1] = np.linspace(0, 1, max(1, a1 - a0))[: len(e[a0:a1])]
    e[a1:h1] = 1
    rest = np.arange(N - h1) / SR
    e[h1:] = np.exp(-rest / max(release, 1e-3) * 4.6)  # ~-40 dB at `release`
    return e


def tone(freq, kind="sine", phase=0.0):
    ph = 2 * np.pi * np.cumsum(np.broadcast_to(freq, (N,))) / SR + phase
    if kind == "sine":
        return np.sin(ph)
    if kind == "square":
        return np.sign(np.sin(ph)) * 0.6
    if kind == "tri":
        return 2 / np.pi * np.arcsin(np.sin(ph))
    if kind == "saw":  # soft saw: a few harmonics
        return sum(np.sin(k * ph) / k for k in range(1, 7)) * 0.6
    raise ValueError(kind)


def lowpass(x, cutoff):
    a = np.exp(-2 * np.pi * cutoff / SR)
    y = np.empty_like(x); acc = 0.0
    for i, v in enumerate(x):  # one-pole; fine for 3.5 s
        acc = (1 - a) * v + a * acc
        y[i] = acc
    return y


def note(n):  # MIDI note -> Hz
    return 440.0 * 2 ** ((n - 69) / 12)


def impact(L, R, at, riser_from=None, gain=1.0):
    """Logo landing hit (v1.6.26, owner: "sound fx when the logo appears"):
    an optional rising noise whoosh into `at`, then a deep pitch-dropping boom,
    a short bright crack and a stereo shimmer tail."""
    if riser_from is not None:
        span = max(0.05, at - riser_from)
        rise = np.clip((t - riser_from) / span, 0, 1) ** 2.2 * (t < at)
        w = lowpass(rng.standard_normal(N), 2500) * rise * 0.30 * gain
        L += w; R += np.roll(w, 180)
    dt_ = np.clip(t - at, 0, None)
    boom = np.sin(2 * np.pi * np.cumsum(38 + 70 * np.exp(-dt_ * 18)) / SR) * env(at, 0.004, 0.05, 0.9) * 0.42 * gain
    L += boom; R += boom
    crack = lowpass(rng.standard_normal(N), 6000) * env(at, 0.001, 0.01, 0.12) * 0.30 * gain
    L += crack; R += np.roll(crack, 90)
    for i, n in enumerate((81, 88, 93)):
        b = (tone(note(n)) + 0.3 * tone(note(n) * 2.01)) * env(at + 0.02 * i, 0.003, 0.0, 0.7) * 0.05 * gain
        pan = (0.25, 0.75, 0.5)[i]
        L += b * (1 - pan); R += b * pan


def ember():
    L = np.zeros(N); R = np.zeros(N)
    # CRT power-on: low hum rising in pitch with the line (0-0.45 s)
    sweep = 55 + 70 * np.clip(t / 0.45, 0, 1) ** 2
    hum = (tone(sweep, "saw") * 0.5 + tone(sweep * 2) * 0.2) * env(0.0, 0.05, 0.35, 0.35)
    L += hum * 0.22; R += hum * 0.22
    # soft noise whoosh while the logo blurs in (0.45-1.35 s)
    noise = lowpass(rng.standard_normal(N), 900) * env(0.45, 0.6, 0.1, 0.6)
    L += noise * 0.35; R += np.roll(noise, 240) * 0.35
    # warm chord swelling as the logo settles (D add9, low to high)
    for n, pan in ((50, 0.5), (57, 0.35), (62, 0.65), (64, 0.3), (66, 0.7), (69, 0.5)):
        v = (tone(note(n), "saw") * 0.35 + tone(note(n) * 1.003)) * env(0.9, 0.5, 0.6, 1.4) * 0.07
        L += v * (1 - pan); R += v * pan
    # shimmer with the shine sweep (1.45-2.25 s): bell-like high partials
    for i, n in enumerate((86, 90, 93, 98, 102)):
        st = 1.45 + i * 0.13
        b = (tone(note(n)) + 0.4 * tone(note(n) * 2.76)) * env(st, 0.005, 0.0, 0.9) * 0.06
        pan = 0.2 + 0.6 * i / 4
        L += b * (1 - pan); R += b * pan
    impact(L, R, 1.3, riser_from=0.55)            # the logo lands (blur settles ~1.35 s)
    return L, R


def pixel():
    L = np.zeros(N); R = np.zeros(N)
    steps, step0, dt = 11, 0.25, 0.085
    scale = (60, 62, 64, 67, 69, 72, 74, 76, 79, 81, 84)  # pentatonic climb
    for i in range(steps - 1):
        st = step0 + i * dt
        v = tone(note(scale[i]), "square") * env(st, 0.002, 0.03, 0.05) * 0.10
        pan = 0.5 + (0.25 if i % 2 else -0.25)
        L += v * (1 - pan); R += v * pan
    lock = step0 + dt * (steps - 1)
    # two-note chime on lock (B5 -> E6), square + sine body
    for n, st in ((83, lock), (88, lock + 0.08)):
        v = (tone(note(n), "square") * 0.5 + tone(note(n))) * env(st, 0.002, 0.05, 0.7) * 0.12
        L += v; R += v
    # low thump under the lock
    thump = tone(note(36) * (1 + 2 * np.exp(-np.clip(t - lock, 0, None) * 30)), "tri") * env(lock, 0.003, 0.02, 0.25) * 0.35
    L += thump; R += thump
    impact(L, R, lock, riser_from=0.3, gain=0.8)   # the logo locks in
    # typing ticks for each letter of the tagline
    tag, type0, tdt = "Grab a beer and play.", 1.75, 0.045
    for i, ch in enumerate(tag):
        if ch == " ":
            continue
        st = type0 + i * tdt
        click = lowpass(rng.standard_normal(N), 4000) * env(st, 0.001, 0.004, 0.02) * 0.10
        click += tone(1900 + 120 * (i % 3), "square") * env(st, 0.001, 0.006, 0.015) * 0.03
        pan = 0.3 + 0.4 * i / len(tag)
        L += click * (1 - pan); R += click * pan
    return L, R


def main():
    style, out = sys.argv[1], sys.argv[2]
    L, R = {"ember": ember, "pixel": pixel}[style]()
    fade = np.clip((DUR - t) / 0.35, 0, 1)  # last 0.35 s, with the picture
    st = np.stack([L * fade, R * fade], axis=1)
    st /= max(1e-9, np.abs(st).max()) / 0.7  # about -3 dBFS
    pcm = (st * 32767).astype("<i2")
    with wave.open(out, "wb") as w:
        w.setnchannels(2); w.setsampwidth(2); w.setframerate(SR); w.writeframes(pcm.tobytes())


if __name__ == "__main__":
    main()
