#!/usr/bin/env python3
"""GPU speech translation sidecar for the MTI SFU.

One WebSocket per listener/speaker pair:

  -> text  {"type":"start","source":"en","target":"zh","rate":16000}
  -> binary int16le mono PCM at `rate`
  <- text  {"type":"ready","engine":"cuda"}
  <- text  {"type":"caption","sourceText":"...","text":"..."}
  <- binary int16le mono 16 kHz PCM of the translated speech

Per utterance the work is spread over four stages so the caption never waits for the voice:

    16 kHz PCM ─► high-pass ─► VAD ─► segmenter ─► denoise + AGC ─► ASR ─► MT ─► TTS
                                                        caption ◄────────┘        │
                                                        speech  ◄─────────────────┘

Engines (all open source): Silero-VAD for endpoints, SenseVoice-Small for ASR,
Qwen2.5-1.5B-Instruct (Apache-2.0) for MT with Opus-MT as fallback,
CosyVoice-300M-SFT for both Chinese and English speech.

Env: SPEECH_ENGINE=auto|gpu|cpu|mock, SPEECH_VAD=auto|silero|energy,
     SPEECH_DENOISE=auto|spectral|off, SPEECH_MT=auto|qwen|marian,
     SPEECH_TTS=auto|cosyvoice|mms, SPEECH_AGC=0|1
"""

import asyncio
import json
import logging
import math
import os
import queue
import re
import sys
import threading
from pathlib import Path

import numpy as np
import websockets
from websockets.exceptions import ConnectionClosed

# huggingface.co is unreachable from the deployment machine: a single HEAD waits 35 s and is
# retried five times. Everything loads from models/ instead, so close the door rather than
# letting some library decide to reach out mid-sentence.
os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")

LOG = logging.getLogger("speech-translate")
HOST = os.environ.get("SPEECH_HOST", "127.0.0.1")
PORT = int(os.environ.get("SPEECH_PORT", "9108"))
ENGINE = os.environ.get("SPEECH_ENGINE", "auto")
VAD_MODE = os.environ.get("SPEECH_VAD", "auto")
DENOISE_MODE = os.environ.get("SPEECH_DENOISE", "auto")
MT_MODE = os.environ.get("SPEECH_MT", "auto")
TTS_MODE = os.environ.get("SPEECH_TTS", "auto")
AGC_ON = os.environ.get("SPEECH_AGC", "1") != "0"
WARMUP = os.environ.get("SPEECH_WARMUP", "1") != "0"

RATE = 16000
FRAME = 512                      # 32 ms, the chunk size Silero-VAD expects at 16 kHz
FRAME_MS = FRAME * 1000 // RATE

# Segmentation. A 0.4 s hangover cut sentences in the middle of a breath; 0.7 s with an
# extra early cut once the utterance is already long keeps both "no fragmenting" and "no 15 s wait".
MIN_SPEECH_MS = 240
HANG_MS = int(os.environ.get("SPEECH_HANG_MS", "700"))
SOFT_SPEECH_MS = int(os.environ.get("SPEECH_SOFT_MS", "6000"))
SOFT_HANG_MS = int(os.environ.get("SPEECH_SOFT_HANG_MS", "320"))
MAX_SPEECH_MS = int(os.environ.get("SPEECH_MAX_MS", "15000"))
PREROLL_MS = int(os.environ.get("SPEECH_PREROLL_MS", "600"))
TAIL_MS = int(os.environ.get("SPEECH_TAIL_MS", "200"))
OVERLAP_MS = int(os.environ.get("SPEECH_OVERLAP_MS", "200"))

TARGET_DBFS = float(os.environ.get("SPEECH_AGC_TARGET", "-20"))

_gpu = None
_gpu_lock = threading.Lock()
MODEL_ROOT = Path(__file__).resolve().parent / "models"
# folder, hub id, weight file, expected bytes. A short file is a partial download.
CATALOG = {
    "asr": ("sensevoice-small", "iic/SenseVoiceSmall", "model.pt", 50_000_000),
    "zh-en": ("opus-mt-zh-en", "Helsinki-NLP/opus-mt-zh-en", "pytorch_model.bin", 312_087_009),
    "en-zh": ("opus-mt-en-zh", "Helsinki-NLP/opus-mt-en-zh", "pytorch_model.bin", 312_087_009),
    "en": ("mms-tts-eng", "facebook/mms-tts-eng", "model.safetensors", 145_227_512),
    "zh": ("cosyvoice-300m-sft", "iic/CosyVoice-300M-SFT", "llm.pt", 1_000_000_000),
    "mt-llm": ("qwen2.5-1.5b-instruct", "Qwen/Qwen2.5-1.5B-Instruct", "config.json", 1),
}


def resolve_model(key):
    folder, repo, marker, size = CATALOG[key]
    path = MODEL_ROOT / folder / marker
    if path.is_file() and path.stat().st_size >= int(size * 0.98):
        return str(path.parent), True
    return repo, False


def _require_local(key):
    """Local weights or a clear error. Downloading is download-models.ps1's job, not the server's."""
    folder = CATALOG[key][0]
    path = MODEL_ROOT / folder
    if key == "asr" and (path / "model.pt").is_file():
        return str(path)
    if key != "asr" and (path / "config.json").is_file():
        return str(path)
    raise RuntimeError(f"models/{folder} 不在，先跑 download-models.ps1 / .sh；本次请求只出字幕不配音/不翻译")


def _rms(samples: np.ndarray) -> float:
    if samples.size == 0:
        return 0.0
    return float(np.sqrt(np.mean(samples.astype(np.float32) ** 2)))


# ---------------------------------------------------------------- audio front end

class Biquad:
    """Stateful second order section, so filtering stays continuous across WebSocket chunks."""

    def __init__(self, b0, b1, b2, a0, a1, a2):
        self.b = (b0 / a0, b1 / a0, b2 / a0)
        self.a = (a1 / a0, a2 / a0)
        self.zi = np.zeros(2, dtype=np.float64)

    def process(self, x: np.ndarray) -> np.ndarray:
        try:
            from scipy.signal import lfilter
        except ImportError:
            return self._loop(x)
        y, self.zi = lfilter(self.b, np.array([1.0, *self.a]), x, zi=self.zi)
        return y.astype(np.float32)

    def _loop(self, x: np.ndarray) -> np.ndarray:
        b0, b1, b2 = self.b
        a1, a2 = self.a
        z1, z2 = float(self.zi[0]), float(self.zi[1])
        out = np.empty(x.size, dtype=np.float32)
        for i in range(x.size):
            xi = float(x[i])
            yi = b0 * xi + z1
            z1 = b1 * xi - a1 * yi + z2
            z2 = b2 * xi - a2 * yi
            out[i] = yi
        self.zi = np.array([z1, z2], dtype=np.float64)
        return out


def _highpass(rate: int, freq: float = 80.0) -> Biquad:
    """Kills rumble, desk thumps and DC that the ASR happily turns into words."""
    w0 = 2 * math.pi * freq / rate
    alpha = math.sin(w0) / (2 * 0.7071)
    cos = math.cos(w0)
    return Biquad((1 + cos) / 2, -(1 + cos), (1 + cos) / 2, 1 + alpha, -2 * cos, 1 - alpha)


def _spectral_gate(x: np.ndarray, rate: int, n_fft: int = 512, hop: int = 256) -> np.ndarray:
    """Conservative Wiener gate. The fallback when noisereduce is not installed."""
    if x.size < n_fft * 4:
        return x
    win = np.hanning(n_fft).astype(np.float32)
    frames = 1 + (x.size - n_fft) // hop
    idx = np.arange(n_fft)[None, :] + hop * np.arange(frames)[:, None]
    spec = np.fft.rfft(x[idx] * win, axis=1)
    mag = np.abs(spec)
    # Noise profile from the quietest fifth of the frames. An utterance always starts with the
    # 600 ms pre-roll, so those frames really are room noise rather than speech.
    energy = mag.sum(axis=1)
    quiet = np.argsort(energy)[:max(1, frames // 5)]
    noise = mag[quiet].mean(axis=0)
    # Conservative on purpose: WebRTC already ran its own suppressor upstream, and an
    # aggressive gate costs more recognition accuracy than the noise it removes.
    gain = np.maximum(mag - noise, 0.35 * mag) / (mag + 1e-9)
    for i in range(1, frames):
        gain[i] = 0.6 * gain[i] + 0.4 * gain[i - 1]
    shaped = np.fft.irfft(spec * gain, n=n_fft, axis=1) * win
    out = np.zeros(frames * hop + n_fft, dtype=np.float32)
    norm = np.zeros_like(out)
    for i in range(frames):
        out[i * hop:i * hop + n_fft] += shaped[i]
        norm[i * hop:i * hop + n_fft] += win ** 2
    # Dividing by a near-zero norm at the very edges produced spikes; blank those few ms instead.
    y = out / np.maximum(norm, 0.05)
    y[norm < 0.05] = 0.0
    return y[:x.size].astype(np.float32)


def _denoise(x: np.ndarray, rate: int) -> np.ndarray:
    mode = DENOISE_MODE
    if mode == "off" or x.size == 0:
        return x
    # Denoise runs before the ASR, on the critical path. Past ~10 s the latency matters more
    # than the last bit of noise: long utterances are the ones the user is waiting on.
    if x.size > rate * 10:
        return x
    if mode in ("auto", "noisereduce"):
        try:
            import noisereduce as nr
            # n_fft=512/hop=128 instead of the defaults (1024/256): 0.03 s instead of 1 s for a
            # three second sentence, with the same noise rejection. This runs on the ASR path, so
            # a second of latency is the difference between "captions follow" and "captions lag".
            y = nr.reduce_noise(y=x, sr=rate, stationary=True, prop_decrease=0.8,
                                n_fft=512, hop_length=128)
            return np.asarray(y, dtype=np.float32)
        except Exception as e:
            LOG.debug("noisereduce unavailable (%s), using spectral gate", e)
            if mode == "noisereduce":
                return x
    try:
        return _spectral_gate(x, rate)
    except Exception as e:
        LOG.debug("spectral gate failed: %s", e)
        return x


def _agc(x: np.ndarray, target_db: float = TARGET_DBFS, max_gain_db: float = 18.0) -> np.ndarray:
    """Far-field speech arrives at -40 dBFS while someone next to the phone is at -12 dBFS."""
    if not AGC_ON or x.size == 0:
        return x
    level = 20 * math.log10(_rms(x) + 1e-9)
    gain_db = min(max_gain_db, max(0.0, target_db - level))
    y = x * (10 ** (gain_db / 20.0))
    peak = float(np.max(np.abs(y)))
    if peak > 0.97:
        y = y * (0.97 / peak)
    return y.astype(np.float32)


def _enhance(x: np.ndarray, rate: int = RATE) -> np.ndarray:
    """Whole-utterance cleanup, run after the sentence is complete so there is no added latency."""
    y = _agc(_denoise(x, rate), TARGET_DBFS, 18.0)
    return np.clip(y, -1.0, 1.0).astype(np.float32)


def _resample(x: np.ndarray, src: int, dst: int) -> np.ndarray:
    if src == dst or x.size == 0:
        return x
    try:
        from scipy.signal import resample_poly
        g = math.gcd(int(src), int(dst))
        return resample_poly(x, dst // g, src // g).astype(np.float32)
    except Exception:
        n = max(1, int(round(x.size * dst / src)))
        return np.interp(np.linspace(0, x.size - 1, n), np.arange(x.size), x).astype(np.float32)


# ---------------------------------------------------------------- VAD

class EnergyVad:
    """Adaptive-threshold fallback. Tracks the noise floor instead of using one fixed RMS."""

    name = "energy"

    def __init__(self):
        self.floor = 200.0

    def prob(self, frame: np.ndarray) -> float:
        level = _rms(frame) * 32768.0
        if level < self.floor * 1.8:
            self.floor = 0.995 * self.floor + 0.005 * level
        return 1.0 if level > max(220.0, self.floor * 3.0) else 0.0

    def reset(self):
        pass


class SileroVad:
    name = "silero"

    def __init__(self):
        from silero_vad import load_silero_vad
        import torch
        try:
            self.model = load_silero_vad(onnx=True)
        except Exception:
            self.model = load_silero_vad()
        self.torch = torch
        self.last = 0.0

    def prob(self, frame: np.ndarray) -> float:
        tensor = self.torch.from_numpy(np.ascontiguousarray(frame, dtype=np.float32))
        try:
            value = float(self.model(tensor, RATE).item())
        except Exception:
            value = self.last
        # Hysteresis: start at 0.5, stay in speech until it drops under 0.35.
        if value >= 0.5 or (self.last >= 0.5 and value >= 0.35):
            self.last = max(value, 0.5)
            return self.last
        self.last = value
        return value

    def reset(self):
        self.last = 0.0
        try:
            self.model.reset_states()
        except Exception:
            pass


def make_vad():
    if VAD_MODE in ("auto", "silero"):
        try:
            vad = SileroVad()
            LOG.info("VAD: silero")
            return vad
        except Exception as e:
            if VAD_MODE == "silero":
                LOG.warning("Silero-VAD requested but unavailable: %s", e)
            else:
                LOG.info("Silero-VAD not installed (%s); using energy VAD", e)
    return EnergyVad()


# ---------------------------------------------------------------- segmentation

class Segmenter:
    """Frame-level endpointing.

    Two cut conditions, because one threshold cannot be right for both cases:
      * 700 ms of silence always ends a sentence (a breath no longer splits it),
      * 320 ms of silence also ends it once the speaker has been going for 6 s,
      * 15 s is a hard ceiling; the cut then keeps a 200 ms overlap so no word is lost.
    """

    def __init__(self, vad):
        self.vad = vad
        self.rest = np.zeros(0, dtype=np.float32)
        self.frames = []
        self.voice = []
        self.speech_ms = 0
        self.silence_ms = 0
        self.in_speech = False
        self.preroll = []
        self.preroll_samples = 0
        self.preroll_cap = RATE * PREROLL_MS // 1000

    def reset(self):
        self.rest = np.zeros(0, dtype=np.float32)
        self.frames = []
        self.voice = []
        self.speech_ms = 0
        self.silence_ms = 0
        self.in_speech = False
        self.preroll = []
        self.preroll_samples = 0
        self.vad.reset()

    def push(self, chunk: np.ndarray):
        """Returns [(audio, overlap_samples)] for every finished utterance."""
        out = []
        audio = np.concatenate([self.rest, chunk]) if self.rest.size else chunk
        usable = audio.size - audio.size % FRAME
        self.rest = audio[usable:].copy()
        for i in range(0, usable, FRAME):
            frame = audio[i:i + FRAME]
            done = self._frame(frame)
            if done is not None:
                out.append(done)
        return out

    def _keep_preroll(self, frame):
        self.preroll.append(frame)
        self.preroll_samples += frame.size
        while self.preroll_samples > self.preroll_cap and self.preroll:
            self.preroll_samples -= self.preroll.pop(0).size

    def _frame(self, frame):
        voice = self.vad.prob(frame) >= 0.5
        if not self.in_speech:
            if not voice:
                self._keep_preroll(frame)
                return None
            self.in_speech = True
            self.frames = list(self.preroll)
            self.voice = [False] * len(self.frames)
            self.preroll = []
            self.preroll_samples = 0
            self.speech_ms = 0
            self.silence_ms = 0
            self.frames.append(frame)
            self.voice.append(True)
            self.speech_ms += FRAME_MS
            return None

        self.frames.append(frame)
        self.voice.append(voice)
        if voice:
            self.speech_ms += FRAME_MS
            self.silence_ms = 0
        else:
            self.silence_ms += FRAME_MS

        hard = self.silence_ms >= HANG_MS
        soft = self.speech_ms >= SOFT_SPEECH_MS and self.silence_ms >= SOFT_HANG_MS
        maxed = self.speech_ms >= MAX_SPEECH_MS
        if self.speech_ms < MIN_SPEECH_MS or not (hard or soft or maxed):
            return None
        return self._emit(maxed)

    def _emit(self, maxed: bool):
        frames = self.frames
        if maxed:
            # Hard ceiling: keep a short overlap and let _strip_overlap drop the repeated words.
            audio = np.concatenate(frames).astype(np.float32)
            overlap = min(audio.size, RATE * OVERLAP_MS // 1000)
            carry = audio[audio.size - overlap:]
            self.frames = [carry]
            self.voice = [True]
            self.preroll = []
            self.preroll_samples = 0
            self.in_speech = True
            self.speech_ms = overlap * 1000 // RATE
            self.silence_ms = 0
            return audio, overlap
        # Cut after the last voiced frame, keeping TAIL_MS of the silence behind it: ASR models
        # do better when the tail is still there, and the rest goes back to the next pre-roll.
        last = len(frames) - 1
        while last >= 0 and not self.voice[last]:
            last -= 1
        if last < 0:
            end = len(frames)
        else:
            end = min(len(frames), last + 1 + max(1, TAIL_MS // FRAME_MS))
        audio = np.concatenate(frames[:end]).astype(np.float32)
        for frame in frames[end:]:
            self._keep_preroll(frame)
        self.frames = []
        self.voice = []
        self.in_speech = False
        self.speech_ms = 0
        self.silence_ms = 0
        self.vad.reset()
        return audio, 0


def _strip_overlap(text: str, previous_tail: str) -> str:
    """The hard cut re-sends 200 ms of audio; drop the words the previous sentence already covered."""
    if not previous_tail or not text:
        return text
    limit = min(len(previous_tail), len(text), 8)
    for n in range(limit, 1, -1):
        if previous_tail[-n:] == text[:n]:
            return text[n:].lstrip()
    return text


# ---------------------------------------------------------------- engines

def _tone(freq: float, seconds: float) -> bytes:
    n = int(RATE * seconds)
    t = np.arange(n, dtype=np.float32) / RATE
    return (np.sin(2 * np.pi * freq * t) * 8000).astype(np.int16).tobytes()


class MockEngine:
    """Tone + caption so the SFU path can be tried before GPU models are installed."""

    name = "mock"

    def transcribe(self, audio, source: str) -> str:
        return "hello" if source == "en" else "你好"

    def translate(self, text: str, source: str, target: str, context: str = "") -> str:
        return "你好" if target == "zh" else "hello"

    def synth(self, text: str, target: str):
        yield _tone(180 if target == "zh" else 440, 0.25)

    def speak_document(self, text: str, lang: str):
        raise RuntimeError("朗读服务在模拟模式，没有真实语音")

    def warmup(self):
        pass


LANG_NAMES = {"zh": "简体中文", "en": "English"}


class GpuEngine:
    """Silero-VAD + SenseVoice + Qwen2.5 (or Opus-MT) + CosyVoice."""

    def __init__(self, device):
        import torch

        self.torch = torch
        self.device = device
        self.name = "cuda" if device == "cuda" else "cpu"
        compute = os.environ.get("SPEECH_COMPUTE")
        self.compute = compute or ("float16" if device == "cuda" else "int8")
        self.asr = None
        self.mt = {}
        self.tok = {}
        self.tts = {}
        self.tts_tok = {}
        self.qwen = None
        self.mt_kind = ""
        self.cosy = None
        self.cosy_zh = ""
        self.cosy_en = ""
        self.cosy_rate = 22050
        # Serialises model loading only. _gpu_lock is for inference and must never be held while
        # weights are being read from disk or downloaded.
        self.load_lock = threading.Lock()
        if device == "cuda":
            LOG.info("translation will use %s", torch.cuda.get_device_name(0))
        else:
            LOG.info("translation will use CPU")

    # -- ASR ----------------------------------------------------------

    def _ensure_asr(self):
        if self.asr is not None:
            return
        with self.load_lock:
            if self.asr is not None:
                return
            from funasr import AutoModel
            source = _require_local("asr")
            LOG.info("loading SenseVoice from %s", source)
            self.asr = AutoModel(
                model=source,
                device="cuda:0" if self.device == "cuda" else "cpu",
                disable_update=True,
                disable_pbar=True,
                disable_log=True,
            )

    def transcribe(self, audio: np.ndarray, source: str) -> str:
        self._ensure_asr()
        with _gpu_lock:
            # "auto" instead of pinning source: people mix Chinese and English in one sentence and a
            # forced language turns the other half into gibberish.
            try:
                result = self.asr.generate(
                    input=np.ascontiguousarray(audio, dtype=np.float32),
                    language="auto",
                    use_itn=True,
                    disable_pbar=True,
                )
            except Exception:
                result = self.asr.generate(
                    input=np.ascontiguousarray(audio, dtype=np.float32),
                    language="zh" if source == "zh" else "en",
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
        bare = re.sub(r"[\s。！？!?.,，、…~]+", "", text)
        if bare in {"嗯", "啊", "呃", "哦", "噢", "唔", "额", "唉"}:
            return ""
        return text

    # -- MT -----------------------------------------------------------

    def _ensure_mt(self):
        if self.qwen is not None or self.mt_kind:
            return
        with self.load_lock:
            if self.qwen is not None or self.mt_kind:
                return
            if MT_MODE in ("auto", "qwen") and self._try_qwen():
                return
            # Opus-MT directions load on demand: a missing en→zh folder must not break zh→en.
            self.mt_kind = "marian"
            LOG.info("translator: Opus-MT (per direction, loaded on demand)")

    def _try_qwen(self):
        folder, repo, marker, _size = CATALOG["mt-llm"]
        local = MODEL_ROOT / folder
        if not (local / marker).is_file():
            # Never reach for the network here. On this machine huggingface.co times out after
            # 35 s per HEAD with five retries, and the caller is holding the load lock the whole
            # time, which stalls every translation in flight.
            LOG.info("models/%s not on disk, translator falls back to Opus-MT "
                     "(run download-models.ps1 / .sh to enable Qwen2.5)", folder)
            return False
        try:
            from transformers import AutoModelForCausalLM, AutoTokenizer
            LOG.info("loading translator %s", local)
            dtype = self.torch.float16 if self.device == "cuda" else self.torch.float32
            tok = AutoTokenizer.from_pretrained(str(local), local_files_only=True)
            model = AutoModelForCausalLM.from_pretrained(
                str(local), torch_dtype=dtype, local_files_only=True
            ).to(self.device).eval()
            self.qwen = (tok, model)
            self.mt_kind = "qwen"
            LOG.info("translator ready: Qwen2.5-1.5B-Instruct")
            return True
        except Exception as e:
            LOG.warning("Qwen weights under models/%s are incomplete (%s); falling back to Opus-MT",
                    folder, e)
            return False

    def _ensure_marian(self, pair):
        if pair in self.mt:
            return
        with self.load_lock:
            if pair in self.mt:
                return
            from transformers import AutoTokenizer, MarianMTModel
            source = _require_local(pair)
            LOG.info("loading translator %s from %s", pair, source)
            tok = AutoTokenizer.from_pretrained(source, local_files_only=True)
            model = MarianMTModel.from_pretrained(source, local_files_only=True).to(self.device).eval()
            self.tok[pair] = tok
            self.mt[pair] = model
            self.mt_kind = "marian"

    def translate(self, text: str, source: str, target: str, context: str = "") -> str:
        if not text.strip():
            return ""
        self._ensure_mt()
        if self.qwen is None:
            self._ensure_marian(f"{source}-{target}")
        with _gpu_lock:
            if self.qwen is not None:
                return self._qwen_translate(text, source, target, context)
            return self._marian_translate(text, source, target)

    def _qwen_translate(self, text: str, source: str, target: str, context: str) -> str:
        tok, model = self.qwen
        prompt = (
            f"把下面这句{LANG_NAMES.get(source, source)}翻译成{LANG_NAMES.get(target, target)}。"
            "只输出译文，不要解释，不要加引号，不要重复原文。"
        )
        user = (f"上文（仅供理解，不要翻译）：{context}\n" if context else "") + f"原文：{text}"
        messages = [{"role": "system", "content": prompt}, {"role": "user", "content": user}]
        rendered = tok.apply_chat_template(messages, tokenize=False, add_generation_prompt=True)
        ids = tok(rendered, return_tensors="pt").to(self.device)
        with self.torch.no_grad():
            out = model.generate(
                **ids,
                max_new_tokens=192,
                do_sample=False,
                repetition_penalty=1.05,
                pad_token_id=tok.pad_token_id or tok.eos_token_id,
            )
        decoded = tok.decode(out[0][ids["input_ids"].shape[1]:], skip_special_tokens=True)
        return _clean_translation(decoded)

    def _marian_translate(self, text: str, source: str, target: str) -> str:
        pair = f"{source}-{target}"
        # translate() loads the direction before taking the GPU lock; loading inside it would
        # stall every other pipe for seconds.
        tok = self.tok[pair]
        model = self.mt[pair]
        batch = tok([text], return_tensors="pt", padding=True).to(self.device)
        with self.torch.no_grad():
            out = model.generate(**batch, max_new_tokens=192)
        return tok.batch_decode(out, skip_special_tokens=True)[0].strip()

    # -- TTS ----------------------------------------------------------

    def synth(self, text: str, target: str):
        """Stream 16 kHz PCM as it is generated; the caption has already gone out by now."""
        text = (text or "").strip()
        if not text:
            return
        if TTS_MODE in ("auto", "cosyvoice"):
            if self.cosy is None:
                try:
                    self._ensure_cosyvoice()
                except Exception as e:
                    LOG.warning("CosyVoice unavailable (%s); falling back to MMS for %s", e, target)
                    if TTS_MODE == "cosyvoice":
                        return
            if self.cosy is not None:
                with _gpu_lock:
                    for item in self.iter_cosyvoice(text, target):
                        pcm = _to_16k(item["pcm"], item["rate"])
                        if pcm:
                            yield pcm
                return
        for pcm in self._mms_synth(text, target):
            yield pcm

    def _mms_synth(self, text: str, target: str):
        if target == "zh":
            raise RuntimeError("中文配音只有 CosyVoice，models/cosyvoice-300m-sft 不在")
        try:
            self._ensure_tts(target)
        except Exception:
            LOG.exception("voice model for %s is not on disk yet; caption only", target)
            return
        tok = self.tts_tok[target]
        model = self.tts[target]
        payload, _origins = _tts_payload(tok, text)
        inputs = tok(payload, return_tensors="pt").to(self.device)
        with _gpu_lock:
            with self.torch.no_grad():
                wave = model(**inputs, **_speaker_kwargs(model)).waveform.squeeze().detach().cpu().numpy()
            rate = int(model.config.sampling_rate)
        mono = _resample(np.clip(wave, -1.0, 1.0).astype(np.float32), rate, RATE)
        yield (np.clip(mono, -1.0, 1.0) * 32767.0).astype(np.int16).tobytes()

    def _ensure_tts(self, lang):
        if lang in self.tts:
            return
        with self.load_lock:
            if lang in self.tts:
                return
            from transformers import AutoTokenizer, VitsModel
            source = _require_local(lang)
            LOG.info("loading voice %s from %s", lang, source)
            tok = AutoTokenizer.from_pretrained(source, local_files_only=True)
            model = VitsModel.from_pretrained(source, local_files_only=True).to(self.device).eval()
            self.tts_tok[lang] = tok
            self.tts[lang] = model

    # -- document reading (unchanged API used by the cinema feature) ---

    def speak_document(self, text: str, lang: str):
        lang = "zh" if lang == "zh" else "en"
        text = (text or "").strip()
        if not text:
            raise RuntimeError("没有可朗读的文字")
        if lang == "zh":
            return self._collect_cosyvoice(text)
        _folder, local = resolve_model(lang)
        if not local:
            raise RuntimeError("英文语音模型 mms-tts-eng 还没有放在 models 目录里")
        with _gpu_lock:
            self._ensure_tts(lang)
            tok = self.tts_tok[lang]
            model = self.tts[lang]
            payload, origins = _tts_payload(tok, text)
            encoded = tok(payload, return_tensors="pt")
            input_ids = encoded["input_ids"].to(self.device)
            attention = encoded.get("attention_mask")
            if attention is not None:
                attention = attention.to(self.device)
            captured = {}
            predictor = model.duration_predictor
            original = predictor.forward

            def spy(*args, **kwargs):
                result = original(*args, **kwargs)
                captured["log"] = result.detach()
                captured["mask"] = args[1].detach() if len(args) > 1 else None
                return result

            predictor.forward = spy
            try:
                with self.torch.no_grad():
                    wave = model(input_ids, attention_mask=attention, **_speaker_kwargs(model)).waveform
            finally:
                predictor.forward = original
            audio = wave.squeeze().detach().cpu().numpy()
            audio = np.clip(audio, -1.0, 1.0)
            pcm = (audio * 32767.0).astype(np.int16).tobytes()
            rate = int(model.config.sampling_rate)
            frames = _duration_frames(self.torch, captured, model)
            marks = _character_marks(tok, payload, frames, audio.size, rate, model, origins)
            LOG.info("speak %s chars=%d samples=%d marks=%d", lang, len(text), audio.size, len(marks))
            return {"pcm": pcm, "rate": rate, "marks": marks}

    def _collect_cosyvoice(self, text: str):
        with _gpu_lock:
            parts = []
            marks = []
            rate = 22050
            done = 0
            clause = None
            clause_samples = 0
            clause_start = 0
            for item in self.iter_cosyvoice(text, "zh"):
                key = (item["textStart"], item["textEnd"])
                if clause != key:
                    clause = key
                    clause_samples = 0
                    clause_start = done
                n = len(item["pcm"]) // 2
                parts.append(item["pcm"])
                clause_samples += n
                done += n
                rate = item["rate"]
                if item["final"] and clause_samples:
                    span = max(1, item["textEnd"] - item["textStart"])
                    for i in range(span):
                        if text[item["textStart"] + i].isspace():
                            continue
                        marks.append({
                            "pos": item["textStart"] + i,
                            "len": 1,
                            "ms": int((clause_start + clause_samples * i / span) * 1000 / rate),
                        })
            if not parts:
                raise RuntimeError("语音合成没有产生音频")
            LOG.info("speak zh chars=%d samples=%d marks=%d", len(text), done, len(marks))
            return {"pcm": b"".join(parts), "rate": rate, "marks": marks}

    def iter_cosyvoice(self, text: str, lang: str):
        """Yield int16 PCM chunks as CosyVoice generates them."""
        self._ensure_cosyvoice()
        for start, end in _clauses(text, 40):
            piece = text[start:end]
            lead = len(piece) - len(piece.lstrip())
            trail = len(piece) - len(piece.rstrip())
            body_start = start + lead
            body_end = end - trail
            if body_start >= body_end:
                continue
            spoken = text[body_start:body_end]
            if not spoken.strip():
                continue
            spk = self.cosy_zh if _guess_lang(spoken) == "zh" else self.cosy_en
            pending = None
            produced = 0
            # _gpu_lock is held by the caller: threading.Lock is not re-entrant.
            for out in self.cosy.inference_sft(spoken, spk, stream=True):
                pcm = _pcm_from_wave(out["tts_speech"])
                if not pcm:
                    continue
                if pending is not None:
                    yield pending
                pending = {
                    "pcm": pcm,
                    "rate": self.cosy_rate,
                    "textStart": body_start,
                    "textEnd": body_end,
                    "final": False,
                }
                produced += len(pcm) // 2
            if pending is None:
                continue
            pending["final"] = True
            yield pending
            LOG.info("speak cosyvoice chars=%d samples=%d", len(spoken), produced)

    def _ensure_cosyvoice(self):
        if self.cosy is not None:
            return
        with self.load_lock:
            if self.cosy is not None:
                return
            root = Path(__file__).resolve().parent
            sys.path.insert(0, str(root / "third_party" / "CosyVoice-main"))
            sys.path.insert(0, str(root / "third_party" / "Matcha-TTS-main"))
            model_dir = MODEL_ROOT / "cosyvoice-300m-sft"
            marker = model_dir / "llm.pt"
            if not marker.is_file() or marker.stat().st_size < 500_000_000:
                raise RuntimeError("中文语音模型还没有放在 models/cosyvoice-300m-sft")
            _slim_cosyvoice_yaml(model_dir / "cosyvoice.yaml")
            from cosyvoice.cli.cosyvoice import CosyVoice
            LOG.info("loading CosyVoice from %s", model_dir)
            self.cosy = CosyVoice(str(model_dir), load_jit=False, load_trt=False, fp16=False)
            self.cosy_rate = int(self.cosy.sample_rate)
            speakers = list(self.cosy.list_available_spks())
            self.cosy_zh = _pick_speaker(speakers, "中文女")
            self.cosy_en = _pick_speaker(speakers, "英文女")
            LOG.info("CosyVoice ready zh=%s en=%s rate=%s", self.cosy_zh, self.cosy_en, self.cosy_rate)

    def warmup(self):
        """Load every model before the first listener picks a language (20-40 s of dead air otherwise)."""
        if not WARMUP:
            return
        for label, action in (("asr", self._ensure_asr), ("mt", self._ensure_mt),
                              ("tts", self._ensure_cosyvoice)):
            try:
                # No _gpu_lock here: loading takes seconds and the lock must stay free for
                # inference. Each loader guards itself with load_lock instead.
                action()
                LOG.info("warmup %s ok", label)
            except Exception as e:
                LOG.warning("warmup %s failed: %s", label, e)
        if self.qwen is None and self.mt_kind == "marian":
            LOG.info("翻译走 Opus-MT；Qwen2.5 在 models/qwen2.5-1.5b-instruct 时才启用")


def _clean_translation(text: str) -> str:
    out = text.strip().strip('"').strip("“”").strip("'")
    out = re.sub(r"^(译文|翻译|translation)\s*[:：]\s*", "", out, flags=re.I)
    return out.split("\n")[0].strip()


# ---------------------------------------------------------------- runtime

class Utterance:
    __slots__ = ("conv", "audio", "source", "target", "overlap")

    def __init__(self, conv, audio, source, target, overlap):
        self.conv = conv
        self.audio = audio
        self.source = source
        self.target = target
        self.overlap = overlap


class Translation:
    __slots__ = ("conv", "text", "target")

    def __init__(self, conv, text, target):
        self.conv = conv
        self.text = text
        self.target = target


class Runtime:
    """One queue + one worker per stage, so a slow voice never holds back captions."""

    def __init__(self, engine):
        self.engine = engine
        self.asr_q = queue.Queue(maxsize=16)
        self.mt_q = queue.Queue(maxsize=16)
        self.tts_q = queue.Queue(maxsize=4)

    def start(self):
        for name, target in (("asr", self._asr_loop), ("mt", self._mt_loop), ("tts", self._tts_loop)):
            threading.Thread(target=target, name=f"sfu-{name}", daemon=True).start()
        threading.Thread(target=self.engine.warmup, name="sfu-warmup", daemon=True).start()

    def submit(self, utt: Utterance):
        try:
            self.asr_q.put_nowait(utt)
        except queue.Full:
            LOG.warning("ASR backlog full, dropping a %d ms utterance", utt.audio.size * 1000 // RATE)

    def _asr_loop(self):
        while True:
            utt = self.asr_q.get()
            if utt is None:
                continue
            try:
                audio = _enhance(utt.audio)
                text = self.engine.transcribe(audio, utt.source)
                if utt.overlap:
                    text = _strip_overlap(text, utt.conv.tail_text)
                if not text:
                    LOG.info("no speech kept (%d ms)", utt.audio.size * 1000 // RATE)
                    continue
                utt.conv.tail_text = text[-8:]
                self.mt_q.put(Translation(utt.conv, text, utt.target))
            except Exception:
                LOG.exception("ASR failed")

    def _mt_loop(self):
        while True:
            item = self.mt_q.get()
            if item is None:
                continue
            try:
                context = item.conv.context_text()
                translated = self.engine.translate(item.text, item.conv.source, item.target, context)
                if not translated:
                    continue
                item.conv.remember(item.text, translated)
                # Caption first: the listener sees the sentence while the voice is still rendering.
                item.conv.emit_json({"type": "caption", "sourceText": item.text, "text": translated})
                self._queue_tts(Translation(item.conv, translated, item.target))
            except Exception:
                LOG.exception("MT failed")

    def _tts_loop(self):
        while True:
            item = self.tts_q.get()
            if item is None:
                continue
            try:
                for pcm in self.engine.synth(item.text, item.target):
                    if pcm:
                        item.conv.emit_pcm(pcm)
            except Exception:
                LOG.exception("TTS failed")

    def _queue_tts(self, item: Translation):
        try:
            self.tts_q.put_nowait(item)
        except queue.Full:
            # Speech is the only thing allowed to drop: the caption is already on screen.
            try:
                self.tts_q.get_nowait()
                LOG.info("TTS backlog: dropped the oldest sentence")
            except queue.Empty:
                pass
            try:
                self.tts_q.put_nowait(item)
            except queue.Full:
                pass


class Conversation:
    def __init__(self, ws, loop, runtime):
        self.ws = ws
        self.loop = loop
        self.runtime = runtime
        self.out = asyncio.Queue()
        self.source = "en"
        self.target = "zh"
        self.rate = RATE
        # VAD (and its ONNX model) is built on the audio thread: loading it inline would block
        # the event loop for every listener that opens a translation pipe.
        self.vad = None
        self.segmenter = None
        self.highpass = _highpass(RATE)
        self.pcm_q = queue.Queue(maxsize=8)
        self.tail_text = ""
        self.history = []
        self.closed = False
        self.thread = threading.Thread(target=self._audio_loop, name="sfu-audio", daemon=True)

    # -- transport -----------------------------------------------------

    def emit(self, msg):
        if self.closed:
            return
        self.loop.call_soon_threadsafe(self._put, msg)

    def emit_json(self, payload):
        self.emit(json.dumps(payload))

    def emit_pcm(self, pcm: bytes):
        self.emit(pcm)

    def _put(self, msg):
        if self.closed:
            return
        try:
            self.out.put_nowait(msg)
        except asyncio.QueueFull:
            pass

    async def send_loop(self):
        try:
            while not self.closed:
                msg = await self.out.get()
                if msg is None:
                    return
                await self.ws.send(msg)
        except Exception:
            # The socket went away; nothing left to deliver.
            pass

    # -- audio ---------------------------------------------------------

    def start(self):
        self.thread.start()

    def feed(self, data: bytes):
        if self.closed:
            return
        try:
            self.pcm_q.put_nowait(data)
        except queue.Full:
            try:
                self.pcm_q.get_nowait()
            except queue.Empty:
                pass
            LOG.warning("audio backlog full, dropping one chunk")

    def _audio_loop(self):
        while not self.closed:
            data = self.pcm_q.get()
            if data is None:
                break
            try:
                if self.segmenter is None:
                    self.vad = make_vad()
                    self.segmenter = Segmenter(self.vad)
                chunk = np.frombuffer(data, dtype=np.int16).astype(np.float32) / 32768.0
                if chunk.size == 0:
                    continue
                if self.rate != RATE:
                    chunk = _resample(chunk, self.rate, RATE)
                chunk = self.highpass.process(chunk)
                for audio, overlap in self.segmenter.push(chunk):
                    self.runtime.submit(Utterance(self, audio, self.source, self.target, overlap))
            except Exception:
                LOG.exception("audio loop failed")

    def reset_stream(self, source: str, target: str, rate: int):
        self.source = source
        self.target = target
        self.rate = rate if rate > 0 else RATE
        if self.segmenter is not None:
            self.segmenter.reset()
        self.highpass = _highpass(RATE)
        self.tail_text = ""
        self.history = []

    # -- context -------------------------------------------------------

    def remember(self, source_text: str, text: str):
        self.history.append((source_text, text))
        del self.history[:-2]

    def context_text(self) -> str:
        return " / ".join(f"{src} ⇒ {dst}" for src, dst in self.history[-1:])

    def close(self):
        if self.closed:
            return
        self.closed = True
        try:
            self.pcm_q.put_nowait(None)
        except queue.Full:
            pass
        try:
            self.loop.call_soon_threadsafe(self._wake_sender)
        except RuntimeError:
            pass

    def _wake_sender(self):
        try:
            self.out.put_nowait(None)
        except asyncio.QueueFull:
            pass


# ---------------------------------------------------------------- document reading helpers

def _duration_frames(torch, captured, model):
    log_duration = captured.get("log")
    mask = captured.get("mask")
    if log_duration is None or mask is None:
        return []
    rate = float(getattr(model, "speaking_rate", 1.0) or 1.0)
    duration = torch.ceil(torch.exp(log_duration) * mask * (1.0 / rate))
    return [int(v) for v in duration.detach().float().cpu().numpy().reshape(-1)]


def _clauses(text: str, limit: int):
    """Split on punctuation so the first words can be spoken before the rest is ready."""
    breaks = "。！？；\n!?;，、,"
    start = 0
    last = 0
    for i, ch in enumerate(text):
        if ch in breaks:
            last = i + 1
        elif ch == "." and (i + 1 == len(text) or text[i + 1].isspace()):
            last = i + 1
        if i + 1 - start >= limit and last > start:
            yield start, last
            start = last
            last = start
        elif i + 1 - start >= limit:
            yield start, i + 1
            start = i + 1
            last = start
    if start < len(text):
        yield start, len(text)


def _to_16k(pcm: bytes, rate: int) -> bytes:
    """The wire format is always 16 kHz s16le. CosyVoice speaks at 22.05 kHz; sending that
    untouched made the SFU play it 1.38x slower and a tone lower."""
    if not pcm or rate == RATE:
        return pcm
    samples = np.frombuffer(pcm, dtype=np.int16).astype(np.float32) / 32768.0
    mono = _resample(samples, rate, RATE)
    return (np.clip(mono, -1.0, 1.0) * 32767.0).astype(np.int16).tobytes()


def _pcm_from_wave(wave) -> bytes:
    audio = wave.detach().float().cpu().numpy().reshape(-1)
    if audio.size == 0:
        return b""
    audio = np.clip(audio, -1.0, 1.0)
    return (audio * 32767.0).astype(np.int16).tobytes()


def _pick_speaker(speakers, name: str) -> str:
    if name in speakers:
        return name
    if speakers:
        return speakers[0]
    raise RuntimeError("CosyVoice 没有可用的音色")


def _slim_cosyvoice_yaml(path: Path):
    """Drop the training-only tags. They import pyworld, which this machine does not need."""
    if not path.is_file():
        return
    text = path.read_text(encoding="utf-8")
    if "cosyvoice.dataset.processor" not in text:
        return
    kept = []
    skip = False
    for line in text.splitlines():
        if line.startswith("parquet_opener:") or line.startswith("tokenize:") or line.startswith("filter:") \
                or line.startswith("resample:") or line.startswith("compute_fbank:") \
                or line.startswith("parse_embedding:") or line.startswith("shuffle:") \
                or line.startswith("sort:") or line.startswith("batch:") or line.startswith("padding:") \
                or line.startswith("data_pipeline:"):
            skip = True
            continue
        if skip:
            if line and not line.startswith(" ") and not line.startswith("#") and not line.startswith("-") and not line.startswith("]"):
                skip = False
            else:
                continue
        kept.append(line)
    path.write_text("\n".join(kept) + "\n", encoding="utf-8")


def _speaker_kwargs(model):
    if int(getattr(model.config, "num_speakers", 1) or 1) > 1:
        return {"speaker_id": 0}
    return {}


def _needs_pinyin(tokenizer, text):
    if not any("\u4e00" <= ch <= "\u9fff" for ch in text):
        return False
    encoder = getattr(tokenizer, "encoder", {})
    return not any("\u4e00" <= ch <= "\u9fff" for token in encoder for ch in token)


def _tts_payload(tokenizer, text):
    """Return the string the voice model can read, plus original-character indexes."""
    if not _needs_pinyin(tokenizer, text):
        return text, None
    try:
        from pypinyin import Style, lazy_pinyin
    except ImportError as exc:
        raise RuntimeError("中文语音需要 pypinyin，请先安装 pypinyin") from exc
    syllables = lazy_pinyin(text, style=Style.TONE, tone_sandhi=True)
    if len(syllables) != len(text):
        syllables = []
        for ch in text:
            got = lazy_pinyin(ch, style=Style.TONE)
            syllables.append(got[0] if got else ch)
    encoder = tokenizer.encoder
    pieces = []
    origins = []
    for index, syllable in enumerate(syllables[:len(text)]):
        kept = "".join(ch for ch in syllable if ch in encoder)
        if not kept:
            continue
        pieces.append(kept)
        origins.extend([index] * len(kept))
    payload = "".join(pieces)
    if not payload:
        raise RuntimeError("这段文字没有可以朗读的中文")
    return payload, origins


def _character_marks(tokenizer, text, frames, samples, sample_rate, model, origins=None):
    total_ms = 0 if sample_rate <= 0 else int(samples * 1000 / sample_rate)
    if samples <= 0:
        return []
    tokens = tokenizer.tokenize(text)
    if origins is not None and (not frames or len(frames) != len(tokens)):
        return _linear_marks_at(origins, total_ms)
    if not frames or len(frames) != len(tokens):
        return _linear_marks(text, total_ms)
    blank = tokenizer.convert_ids_to_tokens(0) if getattr(tokenizer, "add_blank", False) else None
    if origins is None:
        origins = _source_indexes(tokenizer, text)
        mismatch = _linear_marks(text, total_ms)
    else:
        mismatch = _linear_marks_at(origins, total_ms)
    spoken = [token for token in tokens if token != blank]
    if len(spoken) != len(origins):
        return mismatch
    rates = getattr(model.config, "upsample_rates", None) or [1]
    hop = 1
    for value in rates:
        hop *= int(value)
    predicted = max(1, sum(frames) * hop)
    scale = samples / predicted
    cursor = 0.0
    marks = []
    origin_at = 0
    for token, frame_count in zip(tokens, frames):
        if token != blank and origin_at < len(origins):
            pos = origins[origin_at]
            origin_at += 1
            if not marks or marks[-1]["pos"] != pos:
                marks.append({"pos": int(pos), "len": 1, "ms": int(cursor)})
        cursor += frame_count * hop / sample_rate * 1000.0 * scale
    return marks or _linear_marks(text, total_ms)


def _source_indexes(tokenizer, text):
    work = tokenizer.normalize_text(text) if getattr(tokenizer, "normalize", False) else text
    work = tokenizer._preprocess_char(work)
    if getattr(tokenizer, "is_uroman", False) and re.search(r"[^\x00-\x7F]", work):
        return _uroman_indexes(tokenizer, work, text)
    if len(work) != len(text):
        work = text
    if getattr(tokenizer, "normalize", False):
        return [i for i, ch in enumerate(work) if ch in tokenizer.encoder]
    return list(range(len(work)))


def _uroman_indexes(tokenizer, work, original):
    try:
        import uroman as ur
    except ImportError as exc:
        raise RuntimeError("中文语音需要 uroman，请先安装 uroman") from exc
    romanizer = ur.Uroman()
    indexes = []
    base = original if len(original) == len(work) else work
    for i, ch in enumerate(base):
        if ch.isspace():
            continue
        roman = romanizer.romanize_string(work[i] if i < len(work) else ch)
        roman = "".join(c for c in roman if c in tokenizer.encoder)
        indexes.extend([i] * len(roman))
    return indexes


def _linear_marks(text, total_ms):
    indexes = [i for i, ch in enumerate(text) if not ch.isspace()]
    return _linear_marks_at(indexes or [0], total_ms)


def _linear_marks_at(indexes, total_ms):
    seen = []
    for pos in indexes:
        if not seen or seen[-1] != pos:
            seen.append(pos)
    step = len(seen)
    return [{"pos": int(pos), "len": 1, "ms": int(total_ms * n / step)} for n, pos in enumerate(seen)]


def _guess_lang(text: str) -> str:
    cjk = sum(1 for ch in text if "\u4e00" <= ch <= "\u9fff")
    letters = sum(1 for ch in text if ch.isascii() and ch.isalpha())
    return "zh" if cjk and cjk >= letters else "en"


# ---------------------------------------------------------------- protocol

async def handle(ws):
    loop = asyncio.get_running_loop()
    conv = Conversation(ws, loop, RUNTIME)
    sender = asyncio.create_task(conv.send_loop())
    conv.start()
    conv.emit_json({"type": "ready", "engine": RUNTIME.engine.name})
    try:
        async for message in ws:
            if isinstance(message, str):
                try:
                    msg = json.loads(message)
                except json.JSONDecodeError:
                    continue
                if msg.get("type") == "start":
                    source = msg.get("source") or "en"
                    target = msg.get("target") or ("zh" if source == "en" else "en")
                    conv.reset_stream(source, target, int(msg.get("rate") or RATE))
                    continue
                if msg.get("type") == "speak":
                    spoken = (msg.get("text") or "").strip()
                    lang = msg.get("lang") or _guess_lang(spoken)
                    if msg.get("stream"):
                        asyncio.create_task(_stream_speak(conv, RUNTIME.engine, spoken, lang))
                    else:
                        await _speak_once(conv, RUNTIME.engine, spoken, lang)
                    continue
                continue
            conv.feed(message)
    except ConnectionClosed:
        pass
    finally:
        conv.close()
        sender.cancel()


async def _speak_once(conv, engine, spoken, lang):
    try:
        result = await asyncio.to_thread(engine.speak_document, spoken, lang)
    except Exception as exc:
        LOG.warning("speak failed: %s", exc)
        conv.emit_json({"type": "error", "message": str(exc)})
        return
    conv.emit_json({
        "type": "speech",
        "sampleRate": result["rate"],
        "marks": result["marks"],
        "engine": engine.name,
    })
    conv.emit_pcm(result["pcm"])


async def _stream_speak(conv, engine, text: str, lang: str):
    if not hasattr(engine, "iter_cosyvoice"):
        conv.emit_json({"type": "error", "message": "朗读服务在模拟模式，没有真实语音"})
        return
    loop = asyncio.get_running_loop()
    queue_in = asyncio.Queue()
    stop = threading.Event()

    def run():
        try:
            with _gpu_lock:
                for item in engine.iter_cosyvoice(text, lang):
                    if stop.is_set():
                        return
                    loop.call_soon_threadsafe(queue_in.put_nowait, ("chunk", item))
            loop.call_soon_threadsafe(queue_in.put_nowait, ("end", None))
        except Exception as exc:
            loop.call_soon_threadsafe(queue_in.put_nowait, ("error", exc))

    worker = asyncio.create_task(asyncio.to_thread(run))
    try:
        while True:
            kind, item = await queue_in.get()
            if kind == "end":
                conv.emit_json({"type": "speech-end"})
                break
            if kind == "error":
                LOG.warning("speak failed: %s", item)
                conv.emit_json({"type": "error", "message": str(item)})
                break
            conv.emit_json({
                "type": "speech-chunk",
                "sampleRate": item["rate"],
                "textStart": item["textStart"],
                "textEnd": item["textEnd"],
                "final": item["final"],
            })
            conv.emit_pcm(item["pcm"])
    finally:
        stop.set()
        await worker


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


RUNTIME = None


async def main():
    global _gpu, RUNTIME
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    _gpu = load_engine()
    RUNTIME = Runtime(_gpu)
    RUNTIME.start()
    LOG.info("listening on ws://%s:%s/v1/stream engine=%s", HOST, PORT, _gpu.name)
    async with websockets.serve(handle, HOST, PORT, max_size=2 ** 22):
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
