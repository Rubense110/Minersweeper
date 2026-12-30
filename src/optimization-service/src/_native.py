"""Optional accelerators. Build locally with make native (C compiler + Expat headers)."""
from ctypes import CDLL, POINTER, c_char_p, c_int, c_uint32, c_uint64, c_void_p
from pathlib import Path


def _load():
    try:
        lib = CDLL(str(Path(__file__).with_name("_fast.so")))
        lib.xes_new.argtypes = []
        lib.xes_new.restype = c_void_p
        lib.xes_feed.argtypes = [c_void_p, c_char_p, c_int]
        lib.xes_feed.restype = c_int
        lib.xes_free.argtypes = [c_void_p, POINTER(c_uint64)]
        lib.xes_free.restype = None
        lib.distances.argtypes = [c_uint32, c_uint32, POINTER(c_uint32), POINTER(c_uint64)]
        lib.distances.restype = c_int
        return lib
    except (OSError, AttributeError):
        return None


lib = _load()


def profile(stream, digest):
    counts = (c_uint64 * 4)()
    parser = lib.xes_new()
    if not parser:
        return None
    try:
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
            if not lib.xes_feed(parser, chunk, len(chunk)):
                return None
        if not lib.xes_feed(parser, b"", 0):
            return None
    finally:
        lib.xes_free(parser, counts)
    return tuple(counts)


def distances(nodes, edges):
    index = {node: i for i, node in enumerate(nodes)}
    if len(index) != len(nodes) or len(index) > 2**20 or len(edges) > 2**29:
        return None
    data = (c_uint32 * (2 * len(edges)))()
    for i, (a, b) in enumerate(edges):
        try:
            data[2*i], data[2*i+1] = index[a], index[b]
        except KeyError:
            raise ValueError("unknown edge endpoint") from None
    result = (c_uint64 * 2)()
    if lib.distances(len(index), len(edges), data, result):
        return tuple(result)
    return None
