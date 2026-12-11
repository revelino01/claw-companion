#!/usr/bin/env python3
"""Export OmniParser V2's icon detector to ONNX for the Android app.

    pip install ultralytics onnx onnxslim
    python tools/export_icon_detect.py

Writes app/src/parse/assets/icon_detect.onnx (not committed; weights are AGPL-3.0).
"""
import shutil
import tempfile
import urllib.request
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper
from ultralytics import YOLO

REVISION = "f55d0750e5b94db2125ef0b45b0fa4a85ddc59b4"
URL = f"https://huggingface.co/microsoft/OmniParser-v2.0/resolve/{REVISION}/icon_detect/model.pt"
ASSET_NAME = "icon_detect.onnx"


def halve_weights(path: str) -> None:
    """Store float32 weights as float16 with a Cast back to float32.

    Halves the file size. ONNX Runtime folds the casts at load time, so inference stays float32.
    """
    model = onnx.load(path)
    graph = model.graph
    casts = []
    for tensor in graph.initializer:
        if tensor.data_type != TensorProto.FLOAT or int(np.prod(tensor.dims)) < 1024:
            continue
        name = tensor.name
        half = numpy_helper.to_array(tensor).astype(np.float16)
        tensor.CopyFrom(numpy_helper.from_array(half, name + "_fp16"))
        casts.append(helper.make_node("Cast", [name + "_fp16"], [name], to=TensorProto.FLOAT))
    nodes = casts + list(graph.node)
    del graph.node[:]
    graph.node.extend(nodes)
    onnx.checker.check_model(model)
    onnx.save(model, path)


def main() -> None:
    out = Path(__file__).resolve().parent.parent / "app/src/parse/assets" / ASSET_NAME
    with tempfile.TemporaryDirectory() as tmp:
        weights = Path(tmp) / "model.pt"
        urllib.request.urlretrieve(URL, weights)
        exported = YOLO(str(weights)).export(
            format="onnx", imgsz=1280, dynamic=True, simplify=True, opset=17, nms=False
        )
        halve_weights(exported)
        out.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(exported, out)
    print(f"Wrote {out} ({out.stat().st_size / 1e6:.1f} MB)")


if __name__ == "__main__":
    main()
