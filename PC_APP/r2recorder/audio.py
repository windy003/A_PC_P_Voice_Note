"""录音、音频播放与 ffmpeg 编码。"""

from __future__ import annotations

import logging
import shutil
import subprocess
import sys
import threading
import time
import uuid
import wave
from pathlib import Path
from typing import Callable

try:  # 音频库缺失时应用仍可启动，只禁用录音/播放。
    import numpy as np
except Exception:  # pragma: no cover - 环境相关
    np = None  # type: ignore[assignment]

try:
    import sounddevice as sd
except Exception:  # pragma: no cover - 环境相关
    sd = None  # type: ignore[assignment]

logger = logging.getLogger(__name__)

AUDIO_AVAILABLE = sd is not None and np is not None
FFMPEG_PATH = shutil.which("ffmpeg")
FFPROBE_PATH = shutil.which("ffprobe")

_CREATE_NO_WINDOW = 0
if sys.platform == "win32":
    _CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)

# PortAudio 的初始化 / 终止、流的打开与关闭都不能并发执行：Pa_Terminate()
# 会释放设备对象，若此时还有流在用就会直接破坏进程堆。录音和播放共用这
# 把锁，保证任何时刻只有一个线程在操作 PortAudio。
_PA_LOCK = threading.RLock()


class AudioError(Exception):
    pass


def ffmpeg_available() -> bool:
    return FFMPEG_PATH is not None


def recording_format_label() -> str:
    return "M4A（AAC）" if ffmpeg_available() else "WAV（PCM）"


def probe_duration_ms(path: str | Path) -> int:
    """读取音频时长；无法判断时返回 0。"""
    path = Path(path)
    try:
        if path.suffix.lower() == ".wav":
            with wave.open(str(path), "rb") as handle:
                rate = handle.getframerate()
                if rate > 0:
                    return max(0, int(handle.getnframes() * 1000 / rate))
    except Exception:
        pass
    if FFPROBE_PATH:
        try:
            result = subprocess.run(
                [
                    FFPROBE_PATH,
                    "-v",
                    "error",
                    "-show_entries",
                    "format=duration",
                    "-of",
                    "default=nw=1:nk=1",
                    str(path),
                ],
                capture_output=True,
                text=True,
                timeout=60,
                creationflags=_CREATE_NO_WINDOW,
            )
            if result.returncode == 0:
                text = (result.stdout or "").strip()
                if text:
                    return max(0, int(float(text) * 1000))
        except Exception:
            pass
    return 0


class Recorder:
    """使用 sounddevice 采集单声道 16-bit PCM。"""

    def __init__(self) -> None:
        self._stream = None
        self._chunks: list = []
        self._lock = threading.Lock()
        self._start_mono = 0.0
        self._started_at_ms = 0
        self._samplerate = 44100
        self.active = False

    @property
    def started_at_ms(self) -> int:
        return self._started_at_ms

    @property
    def samplerate(self) -> int:
        return self._samplerate

    @property
    def elapsed_ms(self) -> int:
        if not self.active:
            return 0
        return max(0, int((time.monotonic() - self._start_mono) * 1000))

    def _callback(self, indata, frames, time_info, status) -> None:
        with self._lock:
            self._chunks.append(indata.copy())

    def start(self) -> None:
        if self.active:
            return
        if not AUDIO_AVAILABLE:
            raise AudioError(
                "缺少音频库 sounddevice / numpy。\n"
                "请在项目文件夹运行：pip install -r requirements.txt"
            )

        with _PA_LOCK:
            if self.active:
                return
            with self._lock:
                self._chunks = []

            candidates = [44100]
            try:
                default_rate = int(
                    round(
                        float(
                            sd.query_devices(kind="input")["default_samplerate"]
                        )
                    )
                )
                if default_rate not in candidates:
                    candidates.append(default_rate)
            except Exception:
                pass

            last_error: Exception | None = None
            for samplerate in candidates:
                stream = None
                try:
                    stream = sd.InputStream(
                        samplerate=samplerate,
                        channels=1,
                        dtype="int16",
                        callback=self._callback,
                    )
                    stream.start()
                except Exception as exc:
                    last_error = exc
                    if stream is not None:
                        try:
                            stream.close()
                        except Exception:
                            pass
                    continue

                self._stream = stream
                self._samplerate = samplerate
                self._start_mono = time.monotonic()
                self._started_at_ms = int(time.time() * 1000)
                self.active = True
                return

            raise AudioError(
                f"无法打开麦克风：{last_error}\n请检查系统麦克风权限或默认输入设备。"
            )

    def stop(self):
        """停止录音并返回 (int16 数组, 采样率, 时长毫秒)。"""
        with _PA_LOCK:
            if not self.active:
                return None, self._samplerate, 0
            self.active = False
            stream, self._stream = self._stream, None
            if stream is not None:
                try:
                    stream.stop()
                except Exception:
                    pass
                try:
                    stream.close()
                except Exception:
                    pass

            duration_ms = max(0, int((time.monotonic() - self._start_mono) * 1000))
            with self._lock:
                chunks = self._chunks
                self._chunks = []

        if not chunks:
            return None, self._samplerate, duration_ms
        data = np.concatenate(chunks, axis=0)
        return data, self._samplerate, duration_ms


def write_wav(path: str | Path, data, samplerate: int) -> None:
    if np is None:
        raise AudioError("缺少 numpy，无法写入录音文件")
    array = np.asarray(data)
    if array.ndim > 1:
        array = array[:, 0]
    array = np.ascontiguousarray(array, dtype="<i2")
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(int(samplerate))
        handle.writeframes(array.tobytes())


def encode_m4a(wav_path: str | Path) -> Path:
    """借助 ffmpeg 把 WAV 转成 M4A；失败时保留 WAV。"""
    wav_path = Path(wav_path)
    if not ffmpeg_available():
        return wav_path
    output = wav_path.with_suffix(".m4a")
    try:
        subprocess.run(
            [
                FFMPEG_PATH,
                "-nostdin",
                "-hide_banner",
                "-loglevel",
                "error",
                "-y",
                "-i",
                str(wav_path),
                "-c:a",
                "aac",
                "-b:a",
                "128k",
                "-ac",
                "1",
                "-ar",
                "44100",
                str(output),
            ],
            check=True,
            capture_output=True,
            timeout=600,
            creationflags=_CREATE_NO_WINDOW,
        )
    except Exception:
        try:
            output.unlink(missing_ok=True)
        except OSError:
            pass
        return wav_path

    if output.exists() and output.stat().st_size > 0:
        try:
            wav_path.unlink()
        except OSError:
            pass
        return output
    return wav_path


def _read_wav(path: Path):
    with wave.open(str(path), "rb") as handle:
        channels = handle.getnchannels()
        sample_width = handle.getsampwidth()
        samplerate = handle.getframerate()
        frames = handle.readframes(handle.getnframes())
    if sample_width != 2:
        raise AudioError("暂不支持该 WAV 编码（仅支持 16-bit PCM）")
    data = np.frombuffer(frames, dtype="<i2")
    if channels > 1:
        data = data.reshape(-1, channels)
    return data.copy(), samplerate


def load_audio(path: str | Path, cache_dir: str | Path):
    if not AUDIO_AVAILABLE:
        raise AudioError("缺少音频库 sounddevice / numpy，无法播放")
    path = Path(path)
    suffix = path.suffix.lower()
    if suffix == ".wav":
        return _read_wav(path)

    if suffix in {".m4a", ".mp4", ".aac", ".mp3", ".flac", ".ogg"}:
        if not ffmpeg_available():
            raise AudioError("播放该格式需要 ffmpeg，请先安装并加入 PATH")
        cache = Path(cache_dir)
        cache.mkdir(parents=True, exist_ok=True)
        temp_wav = cache / f"play-{uuid.uuid4().hex}.wav"
        try:
            subprocess.run(
                [
                    FFMPEG_PATH,
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-y",
                    "-i",
                    str(path),
                    "-vn",
                    "-acodec",
                    "pcm_s16le",
                    "-f",
                    "wav",
                    str(temp_wav),
                ],
                check=True,
                capture_output=True,
                timeout=600,
                creationflags=_CREATE_NO_WINDOW,
            )
            return _read_wav(temp_wav)
        except subprocess.CalledProcessError as exc:
            message = (exc.stderr or b"").decode("utf-8", "replace").strip()
            raise AudioError(f"ffmpeg 解码失败：{message or '未知错误'}") from None
        finally:
            try:
                temp_wav.unlink(missing_ok=True)
            except OSError:
                pass

    raise AudioError(f"不支持的音频格式：{suffix or '未知'}")


def _wasapi_output_device() -> int | None:
    """返回 WASAPI 宿主 API 的默认输出设备索引；不可用时返回 None。

    MME（sounddevice 在 Windows 上的默认宿主 API）不会可靠地唤醒蓝牙/
    节能类音频端点，表现为“播放成功但没有声音”，因此播放优先走 WASAPI。
    """
    if sd is None:
        return None
    try:
        for api in sd.query_hostapis():
            if "WASAPI" not in api["name"]:
                continue
            index = api.get("default_output_device")
            if isinstance(index, int) and index >= 0:
                return index
    except Exception:
        pass
    return None


def _refresh_portaudio() -> None:
    """重新初始化 PortAudio，刷新设备列表与默认设备。

    托盘程序可能运行数天，期间切换/断开蓝牙耳机会让设备索引过期，
    重初始化后才能拿到当前的默认输出设备。
    """
    if sd is None:
        return
    try:
        sd._terminate()
        sd._initialize()
    except Exception:
        pass


def _wasapi_settings():
    """WASAPI 共享模式参数：自动转换格式/采样率，避免打开流失败。"""
    if sd is None:
        return None
    try:
        return sd.WasapiSettings(exclusive=False, auto_convert=True)
    except Exception:
        return None


def _resample(samples, samplerate: int, target_rate: int):
    """线性插值重采样（语音足够用）。

    WASAPI 共享模式要求采样率与设备混音格式一致，否则打不开输出流。
    """
    if np is None or samplerate <= 0 or target_rate <= 0 or samplerate == target_rate:
        return samples
    array = np.asarray(samples)
    if array.shape[0] <= 1:
        return samples
    count = int(round((array.shape[0] / float(samplerate)) * target_rate))
    if count <= 0:
        return samples
    source = np.linspace(0.0, array.shape[0] - 1, num=array.shape[0], dtype=np.float64)
    target = np.linspace(0.0, array.shape[0] - 1, num=count, dtype=np.float64)
    if array.ndim > 1:
        result = np.empty((count, array.shape[1]), dtype=np.float64)
        for channel in range(array.shape[1]):
            result[:, channel] = np.interp(target, source, array[:, channel])
    else:
        result = np.interp(target, source, array)
    result = np.rint(result)
    if np.issubdtype(array.dtype, np.integer):
        limits = np.iinfo(array.dtype)
        result = np.clip(result, limits.min, limits.max)
    return np.ascontiguousarray(result, dtype=array.dtype)


# 蓝牙/节能音频端点闲置一段时间后会休眠：PortAudio 的流能正常写入，
# 但声音会被送进尚未唤醒的端点，表现为“播放成功但没有声音”。
# 解决办法是在同一个输出流里先播一小段静音，把端点唤醒后再放真正的内容。
_PREROLL_IDLE_SECONDS = 120.0
_PREROLL_COLD_SECONDS = 2.0
_PREROLL_WARM_SECONDS = 0.2


class _Playback:
    __slots__ = ("path", "stop_event")

    def __init__(self, path: str):
        self.path = path
        self.stop_event = threading.Event()


_PLAY_CHUNK_SECONDS = 0.1


class Player:
    """同一时间只播放一条录音，由唯一的播放线程独占音频流。

    sounddevice 的 ``play()`` / ``wait()`` / ``stop()`` 使用模块级全局状态：
    ``stop()`` 会关闭当前流，而 ``wait()`` 结束时还会再关闭一次。以前播放
    线程和界面线程会同时关闭同一个 PortAudio 流，导致进程堆损坏闪退
    （Windows 事件 0xc0000374）。这里改为播放线程自己打开、写入、关闭
    输出流，其他线程只通过事件请求停止，不再有跨线程的流操作。
    """

    def __init__(
        self,
        cache_dir: str | Path,
        can_refresh: Callable[[], bool] | None = None,
    ):
        self._cache_dir = Path(cache_dir)
        self._cond = threading.Condition()
        self._token: _Playback | None = None
        self._pending: (
            tuple[_Playback, str, Callable[[str | None], None], Callable[[], None] | None]
            | None
        ) = None
        self._closed = False
        # 重新初始化 PortAudio 会关闭已打开的输入流，录音中不能刷新。
        self._can_refresh = can_refresh
        self._last_play_mono: float | None = None
        self._thread = threading.Thread(
            target=self._run, name="oss-playback", daemon=True
        )
        self._thread.start()

    # ------------------------------------------------------------------ 对外
    def play(
        self,
        path: str | Path,
        on_finished: Callable[[str | None], None],
        on_started: Callable[[], None] | None = None,
    ) -> None:
        if not AUDIO_AVAILABLE:
            raise AudioError("缺少音频库 sounddevice / numpy，无法播放")
        token = _Playback(str(Path(path)))
        with self._cond:
            if self._closed:
                raise AudioError("播放器已关闭")
            # 正在播放的请求立即作废，播放线程会在下一个数据块处退出。
            if self._token is not None:
                self._token.stop_event.set()
            self._pending = (token, token.path, on_finished, on_started)
            self._cond.notify()

    def stop(self) -> None:
        """请求停止播放，不直接操作音频流。"""
        with self._cond:
            if self._token is not None:
                self._token.stop_event.set()
            self._pending = None

    def close(self, timeout: float = 2.0) -> None:
        """停止播放并等待播放线程关闭音频流，退出前调用。"""
        with self._cond:
            self._closed = True
            if self._token is not None:
                self._token.stop_event.set()
            self._pending = None
            self._cond.notify_all()
        thread = self._thread
        if thread.is_alive() and thread is not threading.current_thread():
            thread.join(timeout)

    # ------------------------------------------------------------------ 线程
    def _run(self) -> None:
        while True:
            with self._cond:
                while self._pending is None and not self._closed:
                    self._cond.wait()
                if self._closed and self._pending is None:
                    return
                token, target, on_finished, on_started = self._pending
                self._pending = None
                self._token = token

            error: str | None = None
            try:
                self._play_file(token, target, on_started)
            except Exception as exc:
                error = str(exc) or exc.__class__.__name__
                logger.warning("播放出错：%s", error)
            finally:
                if error is None:
                    # 只有正常播放过才认为端点已被唤醒。
                    self._last_play_mono = time.monotonic()
                with self._cond:
                    if self._token is token:
                        self._token = None
                try:
                    on_finished(error)
                except Exception:
                    pass

    def _play_file(
        self,
        token: _Playback,
        target: str,
        on_started: Callable[[], None] | None,
    ) -> None:
        samples, samplerate = load_audio(target, self._cache_dir)
        if token.stop_event.is_set():
            return
        kwargs, play_rate = self._prepare_output(samplerate)
        samples = _resample(samples, samplerate, play_rate)
        if token.stop_event.is_set():
            return
        logger.info(
            "开始播放：%s（%.1f 秒，%s Hz）",
            Path(target).name,
            (len(samples) / float(play_rate)) if play_rate else 0.0,
            play_rate,
        )
        preroll = self._preroll_seconds()
        if preroll > 0:
            logger.info("输出端点闲置较久，先静音预热 %.1f 秒再播放", preroll)
        try:
            self._stream_out(
                samples, play_rate, token, preroll, kwargs, on_started
            )
        except sd.PortAudioError:
            if token.stop_event.is_set():
                return
            # 设备可能在运行期间被切换或移除，释放后刷新再试一次。
            logger.warning("播放失败，刷新音频设备后重试", exc_info=True)
            time.sleep(0.5)
            kwargs, play_rate = self._prepare_output(samplerate)
            samples = _resample(samples, samplerate, play_rate)
            if token.stop_event.is_set():
                return
            self._stream_out(
                samples,
                play_rate,
                token,
                max(preroll, _PREROLL_COLD_SECONDS),
                kwargs,
                on_started,
            )

    def _prepare_output(self, samplerate: int) -> tuple[dict, int]:
        """选择 WASAPI 默认输出设备，返回播放参数与目标采样率。"""
        with _PA_LOCK:
            if self._can_refresh is None or self._can_refresh():
                _refresh_portaudio()
            device = _wasapi_output_device()
            if device is None:
                logger.info("播放输出设备：未找到 WASAPI，使用系统默认设备")
                return {}, samplerate
            try:
                info = sd.query_devices(device)
                device_rate = int(round(float(info["default_samplerate"])))
            except Exception:
                return {}, samplerate
            logger.info(
                "播放输出设备：%s（WASAPI 设备 %s，混音采样率 %s Hz）",
                info["name"],
                device,
                device_rate,
            )
            kwargs: dict = {"device": device, "latency": 0.1}
            settings = _wasapi_settings()
            if settings is not None:
                kwargs["extra_settings"] = settings
            return kwargs, device_rate if device_rate > 0 else samplerate

    def _preroll_seconds(self) -> float:
        """闲置越久，端点越可能休眠，需要更长的静音预热。"""
        last = self._last_play_mono
        if last is None or (time.monotonic() - last) > _PREROLL_IDLE_SECONDS:
            return _PREROLL_COLD_SECONDS
        return _PREROLL_WARM_SECONDS

    def _stream_out(
        self,
        samples,
        samplerate: int,
        token: _Playback,
        preroll: float,
        kwargs: dict,
        on_started: Callable[[], None] | None,
    ) -> None:
        """播放线程独占输出流：只在这里打开、写入和关闭它。"""
        channels = 1 if samples.ndim == 1 else int(samples.shape[1])
        chunk = max(256, int(round(samplerate * _PLAY_CHUNK_SECONDS)))
        stream = None
        try:
            with _PA_LOCK:
                if token.stop_event.is_set():
                    return
                stream = sd.OutputStream(
                    samplerate=samplerate,
                    channels=channels,
                    dtype="int16",
                    **kwargs,
                )
                stream.start()

            # 先写一段静音预热，把休眠的蓝牙/节能端点唤醒；每写完一小块
            # 就检查一次停止请求，避免界面操作要等到整段音频播完。
            silence_left = max(0, int(round(preroll * samplerate)))
            while silence_left > 0 and not token.stop_event.is_set():
                frames = min(chunk, silence_left)
                stream.write(np.zeros((frames, channels), dtype="int16"))
                silence_left -= frames
            if token.stop_event.is_set():
                return

            # 静音预热结束后再通知界面，进度条才不会提前跑。
            if on_started is not None:
                try:
                    on_started()
                except Exception:
                    pass

            position = 0
            total = int(samples.shape[0])
            while position < total and not token.stop_event.is_set():
                block = samples[position:position + chunk]
                block = np.ascontiguousarray(block, dtype="int16")
                if block.ndim < 2:
                    block = block.reshape(-1, 1)
                stream.write(block)
                position += block.shape[0]
        finally:
            with _PA_LOCK:
                if stream is not None:
                    try:
                        stream.stop()
                    except Exception:
                        pass
                    try:
                        stream.close()
                    except Exception:
                        pass
