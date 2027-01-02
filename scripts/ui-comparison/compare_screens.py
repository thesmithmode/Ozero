"""Compare production Android captures with matching Linux and Windows captures."""
import argparse
import json
import os
from pathlib import Path
import subprocess

from PIL import Image, ImageChops, ImageFilter, ImageStat

from scripts.coverage.screen_pairs import HERE, checked_capture, shard_for, validate_manifest


def validate_source(source, sha, workflow):
    expected = dict(head_sha=sha, status="completed", event="workflow_dispatch", path=f".github/workflows/{workflow}")
    for key, value in expected.items():
        if source.get(key) != value:
            raise ValueError(f"{workflow}: expected {key}={value}, got {source.get(key)}")


def check_run_ids():
    if os.environ["GITHUB_EVENT_NAME"] == "push":
        return
    for role, workflow in (("ANDROID_RUN", "ci.yml"), ("DESKTOP_RUN", "desktop.yml")):
        run_id = os.environ[role]
        if not run_id.isascii() or not run_id.isdecimal():
            raise ValueError(f"{role}: a completed workflow run ID is required")
        endpoint = f"repos/{os.environ['GITHUB_REPOSITORY']}/actions/runs/{run_id}"
        source = json.loads(subprocess.check_output(["gh", "api", endpoint]))
        validate_source(source, os.environ["GITHUB_SHA"], workflow)


def load_capture(directory, pair):
    path = checked_capture(directory, pair)
    with Image.open(path) as raw:
        image = raw.convert("RGB")
    if all(low == high for low, high in image.getextrema()):
        raise ValueError(f"{path}: blank capture")
    return image


def outside_neighborhood(image, reference):
    lower = reference.filter(ImageFilter.MinFilter(5))
    upper = reference.filter(ImageFilter.MaxFilter(5))
    return ImageChops.lighter(ImageChops.subtract(lower, image), ImageChops.subtract(image, upper))


def compare_images(android, desktop, path):
    if android.size != desktop.size:
        raise ValueError(f"different dimensions: Android {android.size}, desktop {desktop.size}")
    delta = ImageChops.difference(android, desktop)
    width, height = android.size
    sheet = Image.new("RGB", (width * 3, height))
    for index, image in enumerate((android, desktop, delta)):
        sheet.paste(image, (width * index, 0))
    path.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(path)
    # Allow two pixels of edge rounding, but detect a missing control even on a large uniform surface.
    diff = Image.new("L", android.size)
    for left, right in zip(android.split(), desktop.split()):
        diff = ImageChops.lighter(diff, outside_neighborhood(left, right))
        diff = ImageChops.lighter(diff, outside_neighborhood(right, left))
    unmatched = diff.point(lambda value: 255 if value > 80 else 0)
    local_peak = unmatched.filter(ImageFilter.BoxBlur(12)).getextrema()[1]
    return {
        "peak_unmatched_in_25px_square": round(local_peak / 255, 4),
        "unmatched_pixels": unmatched.histogram()[255],
        "unmatched_bounds": unmatched.getbbox(),
        "mean_rgb_error": round(max(ImageStat.Stat(delta).mean), 4),
    }, unmatched


def most_unmatched_bands(unmatched):
    width, height = unmatched.size
    bands = []
    for start in range(0, height, 25):
        end = min(start + 25, height)
        band = unmatched.crop((0, start, width, end))
        bounds = band.getbbox()
        if bounds:
            bands.append({"y_start": start, "y_end": end, "x_start": bounds[0], "x_end": bounds[2],
                          "unmatched_pixels": band.histogram()[255]})
    return sorted(bands, key=lambda band: (-band["unmatched_pixels"], band["y_start"]))[:3]


def compare(pairs, android, linux, windows, output):
    output.mkdir(parents=True, exist_ok=True)
    errors = []
    metrics = {}
    failure_bands = {}
    for pair in pairs:
        filename = pair["file"]
        try:
            reference = load_capture(android, pair)
        except (OSError, ValueError) as error:
            errors.append(f"android/{filename}: {error}")
            continue
        shard = shard_for(pair["desktop_class"])
        for platform, directory in (("linux", linux), ("windows", windows / f"desktop-ui-screens-windows-{shard}")):
            key = f"{platform}/{filename}"
            try:
                capture = load_capture(directory, pair)
                result, unmatched = compare_images(reference, capture, output / key)
                metrics[key] = result
                if result["peak_unmatched_in_25px_square"] >= 0.13 or result["mean_rgb_error"] > 20:
                    failure_bands[key] = most_unmatched_bands(unmatched)
                    errors.append(f"{key}: {result}; unmatched bands: {failure_bands[key]}")
            except (OSError, ValueError) as error:
                errors.append(f"{key}: {error}")
    report = {
        "sha": os.getenv("GITHUB_SHA"),
        "android_run": os.getenv("ANDROID_RUN"),
        "desktop_run": os.getenv("DESKTOP_RUN"),
        "metrics": metrics,
        "failure_bands": failure_bands,
        "errors": errors,
    }
    (output / "comparison.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return errors


def main():
    parser = argparse.ArgumentParser()
    for name in ("android", "linux", "windows", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    args = parser.parse_args()
    pairs = json.loads((HERE / "screen_pairs.json").read_text(encoding="utf-8"))
    errors = validate_manifest(pairs) or compare(pairs, **vars(args))
    if errors:
        raise SystemExit("\n".join(errors))
    print(f"Compared {len(pairs)} Android captures with Linux and Windows.")


if __name__ == "__main__":
    main()
