"""Python client, encoder commander, and dataset loader for open-crafter.

- Live game control & sensors: ``Client()`` discovers running games automatically (``opencrafter.discovery``),
  talks over a local Unix/TCP socket, exposes typed wrappers (``input``, ``vision``, ``inventory``,
  ``status``, ``sensors``), and reads zero-copy shared-memory frames via ``FrameReader``.
- Pre-encoded episodes: ``Episode`` and ``EncodedDataset`` read episode folders written by the encoder.
- Offline encoder & on-the-fly streaming dataloaders: ``opencrafter.replay`` commands filtering,
  labeling, encoding, and live headless packet replay into PyTorch / TensorFlow / HuggingFace / NumPy.
"""

from ._version import __version__
from .client import BatchError, Client, ConnectionClosed, RemoteError, default_socket_path
from .discovery import Endpoint, Game, discover
from .episode import EncodedDataset, Episode, EpisodeFrame
from .frames import Frame, FrameReader, RingFormatError, StreamInfo
from .input import Input
from .inventory import Inventory
from .sensors import Sensors
from .status import Status
from .vision import Vision

__all__ = [
    "BatchError",
    "Client",
    "ConnectionClosed",
    "EncodedDataset",
    "Endpoint",
    "Episode",
    "EpisodeFrame",
    "Frame",
    "FrameReader",
    "Game",
    "Input",
    "Inventory",
    "RemoteError",
    "RingFormatError",
    "Sensors",
    "Status",
    "StreamInfo",
    "Vision",
    "__version__",
    "default_socket_path",
    "discover",
]
