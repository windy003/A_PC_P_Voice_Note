"""程序入口：python -m r2recorder 或 python main.py。"""

from __future__ import annotations

import logging
import subprocess
import sys
import time

from . import __version__
from .config import ensure_env_file
from .paths import APP_DIR, CRASH_LOG_PATH, LOG_PATH, ensure_dirs
from .ui.main_window import MainWindow
from .ui.theme import LIGHT

logger = logging.getLogger(__name__)

# 必须保持引用：文件对象被回收后 faulthandler 就拿不到可写的句柄了。
_crash_log_file = None


def _setup_crash_log() -> None:
    """原生崩溃时把各线程的 Python 栈写入 crash.log。

    logging 只能记录 Python 异常；像堆损坏（0xc0000374）这类进程级崩溃
    会让解释器直接消失，只有 faulthandler 能留下现场。
    """
    global _crash_log_file
    try:
        import faulthandler

        ensure_dirs()
        _crash_log_file = open(CRASH_LOG_PATH, "a", encoding="utf-8")
        faulthandler.enable(file=_crash_log_file, all_threads=True)
    except Exception:
        logger.debug("启用崩溃日志失败", exc_info=True)


def _mark_crash_log(text: str) -> None:
    """在 crash.log 里记一条分隔标记，便于区分正常退出和崩溃。"""
    if _crash_log_file is None:
        return
    try:
        _crash_log_file.write(
            f"===== {time.strftime('%Y-%m-%d %H:%M:%S')} {text} =====\n"
        )
        _crash_log_file.flush()
    except Exception:
        pass


def _enable_dpi_awareness() -> None:
    """Windows 高分屏下避免界面发虚。"""
    if sys.platform != "win32":
        return
    try:
        import ctypes

        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass


def _setup_logging() -> None:
    ensure_dirs()
    formatter = logging.Formatter(
        "%(asctime)s %(levelname)s %(name)s: %(message)s"
    )
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    file_handler = logging.FileHandler(LOG_PATH, encoding="utf-8")
    file_handler.setFormatter(formatter)
    root.addHandler(file_handler)
    console = logging.StreamHandler()
    console.setFormatter(formatter)
    root.addHandler(console)


def _set_app_user_model_id() -> None:
    """让任务栏把本程序当作独立应用，显示自己的窗口图标。"""
    if sys.platform != "win32":
        return
    try:
        import ctypes

        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(
            "OSSRecorder.PC"
        )
    except Exception:
        pass


def _launch_command() -> list[str]:
    """重启时的启动命令：打包后直接运行 exe，源码运行用 -m r2recorder。"""
    if getattr(sys, "frozen", False):
        return [sys.executable, *sys.argv[1:]]
    return [sys.executable, "-m", "r2recorder", *sys.argv[1:]]


def _launch_restart() -> None:
    subprocess.Popen(_launch_command(), cwd=str(APP_DIR), close_fds=True)


def main() -> int:
    _set_app_user_model_id()
    _enable_dpi_awareness()
    _setup_logging()
    _setup_crash_log()
    _mark_crash_log(f"启动 OSS 录音机 {__version__}")
    ensure_env_file()
    logger.info("启动 OSS 录音机 %s", __version__)
    try:
        window = MainWindow(LIGHT)
        window.mainloop()
    except Exception:
        logger.exception("程序异常退出")
        _mark_crash_log("程序异常退出")
        raise
    if getattr(window, "restart_requested", False):
        logger.info("正在重启应用")
        _mark_crash_log("正常重启应用")
        try:
            _launch_restart()
        except Exception:
            logger.exception("重启应用失败")
            return 1
    logger.info("已退出")
    _mark_crash_log("正常退出")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
