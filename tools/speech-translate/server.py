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
import sys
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
    "zh": ("cosyvoice-300m-sft", "iic/CosyVoice-300M-SFT", "llm.pt", 1_000_000_000),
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

    def speak_document(self, text: str, lang: str):
        raise RuntimeError("朗读服务在模拟模式，没有真实语音")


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

    def speak_document(self, text: str, lang: str):
        """Synthesize text with this sidecar's voice and return PCM plus character times."""
        lang = "zh" if lang == "zh" else "en"
        text = (text or "").strip()
        if not text:
            raise RuntimeError("没有可朗读的文字")
        if lang == "zh":
            return self._collect_cosyvoice(text)
        _folder, local = resolve_model(lang)
        if not local:
            if lang == "zh":
                raise RuntimeError("中文语音模型还没有放在 models/vits-cmn 目录里")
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
        if getattr(self, "cosy", None) is not None:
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

    def _speak(self, text: str, target: str) -> bytes:
        if target == "zh":
            try:
                return b"".join(item["pcm"] for item in self.iter_cosyvoice(text, "zh"))
            except Exception:
                LOG.exception("chinese voice is not available; caption only")
                return b""
        try:
            self._ensure_tts(target)
        except Exception:
            LOG.exception("voice model for %s is not on disk yet; caption only", target)
            return b""
        tok = self.tts_tok[target]
        model = self.tts[target]
        payload, _origins = _tts_payload(tok, text)
        inputs = tok(payload, return_tensors="pt").to(self.device)
        with self.torch.no_grad():
            wave = model(**inputs, **_speaker_kwargs(model)).waveform.squeeze().detach().cpu().numpy()
        wave = np.clip(wave, -1.0, 1.0)
        return (wave * 32767.0).astype(np.int16).tobytes()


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
            if msg.get("type") == "speak":
                spoken = (msg.get("text") or "").strip()
                lang = msg.get("lang") or _guess_lang(spoken)
                if msg.get("stream"):
                    await _stream_speak(ws, engine, spoken, lang)
                    continue
                try:
                    result = await asyncio.to_thread(engine.speak_document, spoken, lang)
                except Exception as exc:
                    LOG.warning("speak failed: %s", exc)
                    await ws.send(json.dumps({"type": "error", "message": str(exc)}))
                    continue
                await ws.send(json.dumps({
                    "type": "speech",
                    "sampleRate": result["rate"],
                    "marks": result["marks"],
                    "engine": engine.name,
                }))
                await ws.send(result["pcm"])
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


async def _stream_speak(ws, engine, text: str, lang: str):
    if not hasattr(engine, "iter_cosyvoice"):
        await ws.send(json.dumps({"type": "error", "message": "朗读服务在模拟模式，没有真实语音"}, ensure_ascii=False))
        return
    loop = asyncio.get_running_loop()
    queue = asyncio.Queue()
    stop = threading.Event()

    def run():
        try:
            with _gpu_lock:
                for item in engine.iter_cosyvoice(text, lang):
                    if stop.is_set():
                        return
                    loop.call_soon_threadsafe(queue.put_nowait, ("chunk", item))
            loop.call_soon_threadsafe(queue.put_nowait, ("end", None))
        except Exception as exc:
            loop.call_soon_threadsafe(queue.put_nowait, ("error", exc))

    worker = asyncio.create_task(asyncio.to_thread(run))
    try:
        while True:
            kind, item = await queue.get()
            if kind == "end":
                await ws.send(json.dumps({"type": "speech-end"}))
                break
            if kind == "error":
                LOG.warning("speak failed: %s", item)
                await ws.send(json.dumps({"type": "error", "message": str(item)}, ensure_ascii=False))
                break
            await ws.send(json.dumps({
                "type": "speech-chunk",
                "sampleRate": item["rate"],
                "textStart": item["textStart"],
                "textEnd": item["textEnd"],
                "final": item["final"],
            }, ensure_ascii=False))
            await ws.send(item["pcm"])
    finally:
        stop.set()
        await worker


async def main():
    global _gpu
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    _gpu = load_engine()
    LOG.info("listening on ws://%s:%s/v1/stream engine=%s", HOST, PORT, _gpu.name)
    async with websockets.serve(handle, HOST, PORT, max_size=2 ** 22):
        await asyncio.Future()


if __name__ == "__main__":
    asyncio.run(main())
