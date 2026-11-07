#!/usr/bin/env python3
"""GPU speech translation sidecar for the MTI SFU.

One WebSocket per listener/speaker pair.

  -> text  {"type":"start","source":"en","target":"zh","rate":16000}
  -> binary int16le mono PCM at `rate`
  <- text  {"type":"ready"}
  <- text  {"type":"caption","sourceText":"...","text":"..."}
  <- binary int16le mono 16 kHz PCM of the translated speech

SPEECH_ENGINE=auto|gpu|cpu|mock  (mock is a beep; auto uses CUDA when this torch build has it)
"""

import asyncio
import json
import logging
import os
import re
import threading
from pathlib import Path

import numpy as np
import websockets

LOG = logging.getLogger("speech-translate")
HOST = os.environ.get("SPEECH_HOST", "127.0.0.1")
PORT = int(os.environ.get("SPEECH_PORT", "9108"))
ENGINE = os.environ.get("SPEECH_ENGINE", "auto")

_gpu = None
_gpu_lock = threading.Lock()
MODEL_ROOT = Path(__file__).resolve().parent / "models"
# folder, hub id, weight file, expected bytes. A short file is a partial download.
CATALOG = {
    "asr": ("sensevoice-small", "iic/SenseVoiceSmall", "model.pt", 50_000_000),
    "zh-en": ("opus-mt-zh-en", "Helsinki-NLP/opus-mt-zh-en", "pytorch_model.bin", 312_087_009),
    "en-zh": ("opus-mt-en-zh", "Helsinki-NLP/opus-mt-en-zh", "pytorch_model.bin", 312_087_009),
    "en": ("mms-tts-eng", "facebook/mms-tts-eng", "model.safetensors", 145_227_512),
    "zh": ("mms-tts-cmn", "facebook/mms-tts-cmn", "model.safetensors", 50_000_000),
}


def resolve_model(key):
    folder, repo, marker, size = CATALOG[key]
    path = MODEL_ROOT / folder / marker
    if path.is_file() and path.stat().st_size >= int(size * 0.98):
        return str(path.parent), True
    return repo, False


def _rms(samples: np.ndarray) -> float:
    if samples.size == 0:
        return 0.0
    return float(np.sqrt(np.mean(samples.astype(np.float32) ** 2)))


# Energy gate, not a timer. A 1.2 s force-flush was sending mostly silence to Whisper,
# and Whisper's usual guess on that audio is 谢谢, which then translates to "thank you".
SPEECH_RMS = 500
PREROLL = int(16000 * 0.25)
MIN_VOICED = int(16000 * 0.28)
QUIET_HANG = int(16000 * 0.4)
MAX_UTTER = int(16000 * 6)
FRAME = 320  # 20 ms at 16 kHz


class StreamState:
    def __init__(self):
        self.pending = np.zeros(0, dtype=np.int16)
        self.spoke = False
        self.voiced = 0
        self.quiet_run = 0

    def reset_utterance(self):
        self.pending = np.zeros(0, dtype=np.int16)
        self.spoke = False
        self.voiced = 0
        self.quiet_run = 0


def _voiced_and_trail(samples: np.ndarray):
    """How many samples sit in loud frames, and how long the chunk stays quiet at the end."""
    voiced = 0
    trail = 0
    for i in range(0, samples.size, FRAME):
        hop = samples[i:i + FRAME]
        if _rms(hop) >= SPEECH_RMS:
            voiced += hop.size
            trail = 0
        else:
            trail += hop.size
    return voiced, trail


class MockEngine:
    """Tone + caption so the SFU path can be tried before GPU models are installed."""

    name = "mock"

    def feed(self, state: StreamState, pcm: bytes, source: str, target: str):
        chunk = np.frombuffer(pcm, dtype=np.int16)
        state.pending = np.concatenate([state.pending, chunk])
        events = []
        if _rms(chunk) > 400:
            state.spoke = True
        # Flush after a short pause, or every ~1.2 s of buffered speech.
        tail = state.pending[-3200:] if state.pending.size > 3200 else state.pending
        quiet = _rms(tail) < 250
        if state.spoke and (quiet or state.pending.size >= 16000 * 12 // 10):
            text = "hello" if source == "en" else "你好"
            translated = "你好" if target == "zh" else "hello"
            tone = _tone(180 if target == "zh" else 440, 0.25)
            events.append((text, translated, tone))
            state.pending = np.zeros(0, dtype=np.int16)
            state.spoke = False
        return events


def _tone(freq: float, seconds: float) -> bytes:
    n = int(16000 * seconds)
    t = np.arange(n, dtype=np.float32) / 16000.0
    wave = (np.sin(2 * np.pi * freq * t) * 8000).astype(np.int16)
    return wave.tobytes()


class GpuEngine:
    """faster-whisper + MarianMT + MMS-TTS. Prefers the GPU; CPU still translates, it is just slower."""

    def __init__(self, device):
        import torch

        self.torch = torch
        self.device = device
        self.name = "cuda" if device == "cuda" else "cpu"
        compute = os.environ.get("SPEECH_COMPUTE")
        if not compute:
            compute = "float16" if device == "cuda" else "int8"
        self.compute = compute
        self.asr = None
        self.mt = {}
        self.tok = {}
        self.tts = {}
        self.tts_tok = {}
        if device == "cuda":
            LOG.info("translation will use %s", torch.cuda.get_device_name(0))
        else:
            LOG.info("translation will use CPU")

    def feed(self, state: StreamState, pcm: bytes, source: str, target: str):
        chunk = np.frombuffer(pcm, dtype=np.int16)
        if chunk.size == 0:
            return []
        voiced, trail = _voiced_and_trail(chunk)
        state.pending = np.concatenate([state.pending, chunk])
        state.voiced += voiced
        if voiced:
            state.spoke = True
            state.quiet_run = trail
        else:
            state.quiet_run += chunk.size
        if not state.spoke:
            if state.pending.size > PREROLL:
                state.pending = state.pending[-PREROLL:]
            return []
        ready = state.voiced >= MIN_VOICED and (
            state.quiet_run >= QUIET_HANG or state.pending.size >= MAX_UTTER
        )
        if not ready:
            return []
        audio = state.pending.astype(np.float32) / 32768.0
        voiced_ms = int(state.voiced * 1000 / 16000)
        state.reset_utterance()
        with _gpu_lock:
            text = self._transcribe(audio, source)
            if not text:
                LOG.info("no speech kept (%d ms voiced)", voiced_ms)
                return []
            translated = self._translate(text, source, target)
            if not translated:
                return []
            LOG.info("translate %s→%s %r -> %r", source, target, text, translated)
            speech = self._speak(translated, target)
        return [(text, translated, speech)]

    def _ensure_asr(self):
        if self.asr is not None:
            return
        from funasr import AutoModel
        source, _local = resolve_model("asr")
        LOG.info("loading SenseVoice from %s", source)
        self.asr = AutoModel(
            model=source,
            device="cuda:0" if self.device == "cuda" else "cpu",
            disable_update=True,
            disable_pbar=True,
            disable_log=True,
        )

    def _ensure_mt(self, pair):
        if pair in self.mt:
            return
        from transformers import AutoTokenizer, MarianMTModel
        source, local = resolve_model(pair)
        LOG.info("loading translator %s from %s", pair, source)
        tok = AutoTokenizer.from_pretrained(source, local_files_only=local)
        model = MarianMTModel.from_pretrained(source, local_files_only=local).to(self.device).eval()
        self.tok[pair] = tok
        self.mt[pair] = model

    def _ensure_tts(self, lang):
        if lang in self.tts:
            return
        from transformers import AutoTokenizer, VitsModel
        source, local = resolve_model(lang)
        LOG.info("loading voice %s from %s", lang, source)
        tok = AutoTokenizer.from_pretrained(source, local_files_only=local)
        model = VitsModel.from_pretrained(source, local_files_only=local).to(self.device).eval()
        self.tts_tok[lang] = tok
        self.tts[lang] = model

    def _transcribe(self, audio: np.ndarray, source: str) -> str:
        self._ensure_asr()
        lang = "zh" if source == "zh" else "en"
        result = self.asr.generate(
            input=np.ascontiguousarray(audio, dtype=np.float32),
            language=lang,
            use_itn=True,
            disable_pbar=True,
        )
        if not result:
            return ""
        raw = result[0].get("text", "") if isinstance(result[0], dict) else str(result[0])
        if "nospeech" in raw.lower():
            return ""
        text = re.sub(r"<\|[^|>]*\|>", "", raw)
        text = re.sub(r"\s+", " ", text).strip()
        # SenseVoice still emits a filler on digital silence. Do not speak that.
        bare = re.sub(r"[\s。！？!?.,，、…~]+", "", text)
        if bare in {"嗯", "啊", "呃", "哦", "噢", "唔", "额", "唉"}:
            return ""
        return text

    def _translate(self, text: str, source: str, target: str) -> str:
        pair = f"{source}-{target}"
        self._ensure_mt(pair)
        tok = self.tok[pair]
        model = self.mt[pair]
        batch = tok([text], return_tensors="pt", padding=True).to(self.device)
        with self.torch.no_grad():
            out = model.generate(**batch, max_new_tokens=128)
        return tok.batch_decode(out, skip_special_tokens=True)[0].strip()

    def _speak(self, text: str, target: str) -> bytes:
        try:
            self._ensure_tts(target)
        except Exception:
            LOG.exception("voice model for %s is not on disk yet; caption only", target)
            return b""
        tok = self.tts_tok[target]
        model = self.tts[target]
        inputs = tok(text, return_tensors="pt").to(self.device)
        with self.torch.no_grad():
            wave = model(**inputs).waveform.squeeze().detach().cpu().numpy()
        wave = np.clip(wave, -1.0, 1.0)
        return (wave * 32767.0).astype(np.int16).tobytes()


def load_engine():
    mode = ENGINE
    if mode == "mock":
        LOG.warning("SPEECH_ENGINE=mock: captions and a tone only, no real translation")
        return MockEngine()
    if mode not in ("gpu", "auto", "cpu"):
        raise SystemExit(f"unknown SPEECH_ENGINE={mode}")
    import torch
    device = "cuda" if mode != "cpu" and torch.cuda.is_available() else "cpu"
    if device == "cpu" and mode != "cpu":
        LOG.warning(
            "PyTorch was built without CUDA, so translation runs on CPU. "
            "This machine has an NVIDIA GPU; reinstall torch from the cu128 index to use it."
        )
    return GpuEngine(device)


async def handle(ws):
    engine = _gpu
    state = StreamState()
    source, target = "en", "zh"
    await ws.send(json.dumps({"type": "ready", "engine": engine.name}))
    async for message in ws:
        if isinstance(message, str):
            try:
                msg = json.loads(message)
            except json.JSONDecodeError:
                continue
            if msg.get("type") == "start":
                source = msg.get("source") or "en"
                target = msg.get("target") or ("zh" if source == "en" else "en")
                state = StreamState()
            continue
        events = await asyncio.to_thread(engine.feed, state, message, source, target)
        for src_text, text, pcm in events:
            await ws.send(json.dumps({
                "type": "caption",
                "sourceText": src_text,
                "text": text,
            }))
            if pcm:
                await ws.send(pcm)


async def main():
    global _gpu
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    _gpu = load_engine()
    LOG.info("listening on ws://%s:%s/v1/stream engine=%s", HOST, PORT, _gpu.name)
    async with websockets.serve(handle, HOST, PORT, max_size=2 ** 22):
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
