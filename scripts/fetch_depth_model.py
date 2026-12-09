import json
import os
import sys
import urllib.request

TARGET_PATH = "app/src/main/assets/models/depth_anything_v2.onnx"
os.makedirs(os.path.dirname(TARGET_PATH), exist_ok=True)

HEADERS = {"User-Agent": "Refocus-SAROTECH-Builder/3.0"}

# Verified Hugging Face ONNX repos hosting Depth Anything V2 Small / Depth Anything Small
CANDIDATE_REPOS = [
    ("onnx-community/depth-anything-v2-small", "onnx"),
    ("onnx-community/depth-anything-v2-small-hf", "onnx"),
    ("Xenova/depth-anything-small-hf", "onnx"),
]

# Prefer INT8 / UINT8 quantized float32-I/O ONNX (~25MB), fallback to full FP32 (~98MB)
PREFERRED_NAMES = [
    "model_quantized.onnx",
    "model_uint8.onnx",
    "model_int8.onnx",
    "model.onnx",
]


def fetch_json(url):
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def download_file(url, dst):
    print(f"Downloading: {url}")
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=180) as resp, open(dst, "wb") as out:
        total = 0
        while True:
            chunk = resp.read(1024 * 256)
            if not chunk:
                break
            out.write(chunk)
            total += len(chunk)
    print(f"Downloaded {total / (1024 * 1024):.2f} MB -> {dst}")
    return total


def verify_onnx_model(path):
    import numpy as np
    import onnxruntime as ort

    sess = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    inp = sess.get_inputs()[0]
    out = sess.get_outputs()[0]
    print(f"Model Input:  name={inp.name}, shape={inp.shape}, type={inp.type}")
    print(f"Model Output: name={out.name}, shape={out.shape}, type={out.type}")

    if "float" not in inp.type.lower() or "float16" in inp.type.lower():
        raise RuntimeError(f"Unsupported input type {inp.type}; need float32")

    h = inp.shape[2] if isinstance(inp.shape[2], int) and inp.shape[2] > 0 else 518
    w = inp.shape[3] if isinstance(inp.shape[3], int) and inp.shape[3] > 0 else 518
    dummy = np.zeros((1, 3, h, w), dtype=np.float32)
    res = sess.run(None, {inp.name: dummy})[0]
    print(f"Test inference PASSED! Output array shape={res.shape}, dtype={res.dtype}")
    return True


def main():
    if os.path.exists(TARGET_PATH) and os.path.getsize(TARGET_PATH) > 5_000_000:
        print("Existing depth model found, verifying...")
        try:
            verify_onnx_model(TARGET_PATH)
            return 0
        except Exception as e:
            print(f"Existing model invalid ({e}), re-downloading...")

    for repo, subdir in CANDIDATE_REPOS:
        api_url = f"https://huggingface.co/api/models/{repo}/tree/main/{subdir}"
        try:
            entries = fetch_json(api_url)
        except Exception as e:
            print(f"Skipping {repo}: API query failed ({e})")
            continue

        available = {os.path.basename(item["path"]): item["path"] for item in entries if item.get("type") == "file"}
        print(f"Repo {repo} available onnx files: {sorted(available.keys())}")

        ordered = [name for name in PREFERRED_NAMES if name in available]
        for name in sorted(available.keys()):
            if name.endswith(".onnx") and "fp16" not in name.lower() and name not in ordered:
                ordered.append(name)

        for fname in ordered:
            rel_path = available[fname]
            dl_url = f"https://huggingface.co/{repo}/resolve/main/{rel_path}"
            try:
                size = download_file(dl_url, TARGET_PATH)
                if size < 5_000_000:
                    print(f"File too small ({size} bytes), skipping.")
                    continue
                verify_onnx_model(TARGET_PATH)
                print(f"SUCCESS: Bundled verified 3D Depth AI model from {repo}/{rel_path}")
                return 0
            except Exception as e:
                print(f"Candidate {repo}/{rel_path} failed verification: {e}")
                if os.path.exists(TARGET_PATH):
                    os.remove(TARGET_PATH)

    print("ERROR: Could not download a verified Depth Anything V2 ONNX model.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
