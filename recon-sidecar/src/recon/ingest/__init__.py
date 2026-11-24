"""Frame sources: WHEP, local video file."""

from .base import Frame, FrameQueue, FrameSource
from .video_file_source import VideoFileSource
from .whep_source import WhepError, WhepSource

__all__ = ["Frame", "FrameQueue", "FrameSource", "VideoFileSource", "WhepSource", "WhepError"]
