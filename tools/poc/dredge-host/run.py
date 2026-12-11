"""Run the real Kotlin DREDGE artwork/family policy on a laptop, without Gradle or Android."""
import argparse
import base64
import hashlib
import html
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import urllib.parse
import urllib.request
from datetime import datetime, timezone

from PIL import Image, ImageOps

ROOT = Path(__file__).resolve().parents[3]
HERE = Path(__file__).resolve().parent
GOG_ID = "1744110647"
NAMESPACE = "8b454b47f5544fc6829cf0fed42ebae0"
EPIC_ITEM = "eac6533129434f98a6b04a81cbcaf357"
SOURCES = [
    "app/src/main/java/app/gamenative/library/canonical/artwork/ArtworkFingerprint.kt",
    "app/src/main/java/app/gamenative/library/canonical/artwork/ArtworkUrlPolicy.kt",
    "app/src/main/java/app/gamenative/library/canonical/CanonicalGameFamilyProjection.kt",
    "app/src/main/java/app/gamenative/library/canonical/CanonicalLibraryModels.kt",
    "app/src/main/java/app/gamenative/library/canonical/catalog/SteamCatalogNormalization.kt",
    "app/src/main/java/app/gamenative/data/canonical/CanonicalIdentity.kt",
    "app/src/main/java/app/gamenative/data/canonical/CanonicalMatching.kt",
    "app/src/main/java/app/gamenative/data/canonical/StableSourceIdValidation.kt",
]
PUBLIC_HOSTS = {"api.gog.com", "gamesdb.gog.com", "api.egdata.app", "images.gog.com", "cdn1.epicgames.com"}


class NoRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def sha(data):
    return hashlib.sha256(data).hexdigest()


def fetch(url, limit, evidence):
    parsed = urllib.parse.urlsplit(url)
    assert parsed.scheme == "https" and parsed.hostname in PUBLIC_HOSTS
    assert not parsed.username and not parsed.password and parsed.port in (None, 443)
    request = urllib.request.Request(url, headers={"User-Agent": "GameNative-Dredge-POC/1.0"})
    with urllib.request.build_opener(NoRedirects).open(request, timeout=20) as response:
        data = response.read(limit + 1)
        assert len(data) <= limit, "Body limit exceeded"
        evidence.append({"url": url, "status": response.status, "effective_url": response.url,
                         "bytes": len(data), "sha256": sha(data), "content_type": response.headers.get_content_type(),
                         "observed_utc": datetime.now(timezone.utc).isoformat()})
        return data


def acquire(output):
    evidence = []
    gog = json.loads(fetch(f"https://api.gog.com/products/{GOG_ID}?expand=description,screenshots", 1048576, evidence))
    gamesdb = json.loads(fetch(f"https://gamesdb.gog.com/platforms/gog/external_releases/{GOG_ID}", 1048576, evidence))
    epic = json.loads(fetch(f"https://api.egdata.app/items/{EPIC_ITEM}", 1048576, evidence))
    assert str(gog["id"]) == GOG_ID and str(gamesdb["external_id"]) == GOG_ID
    assert gog["title"].casefold() == "dredge"
    assert epic["id"] == EPIC_ITEM and epic["namespace"] == NAMESPACE and epic["title"] == "DREDGE"
    assert "mainGameItem" not in epic and any(x["path"] == "games" for x in epic["categories"])
    epic_app_ids = {x["appId"] for x in epic["releaseInfo"]}
    gog_epic_ids = {x["external_id"] for x in gamesdb["game"]["releases"] if x["platform_id"] == "epic"}
    assert epic_app_ids & gog_epic_ids, "Executable app identity does not match GOG's cross-reference"
    tall = [x for x in epic["keyImages"] if x["type"] == "DieselGameBoxTall"]
    assert len(tall) == 1, "Native Epic portrait image missing/ambiguous; do not substitute offer artwork"
    template = gamesdb["game"]["vertical_cover"]["url_format"]
    gog_cover = template.replace("{formatter}", "_glx_vertical_cover").replace("{ext}", "webp")
    developers = gog.get("developers") or []
    inputs = {
        "gog.id": GOG_ID, "gog.title": gog["title"], "gog.cover": gog_cover,
        "gog.nativeDeveloper": developers[0].get("name", "") if developers else "",
        "gog.gamesdbDeveloper": gamesdb["game"]["developers"][0]["name"],
        "epic.namespace": NAMESPACE, "epic.item": EPIC_ITEM, "epic.title": epic["title"],
        "epic.cover": tall[0]["url"], "epic.developer": epic.get("developer", ""),
    }
    # The public native GOG response does not supply developers. This is an observed absence,
    # not permission to remove a known developer from a real native row.
    selected = {"inputs": inputs, "gog_developer_field_present": "developers" in gog,
                "gog_gamesdb_cover_template": template, "epic_executable_app_ids": sorted(epic_app_ids),
                "gog_epic_cross_reference": sorted(gog_epic_ids),
                "epic_metadata_authority": "public EGData mirror of catalog item; direct anonymous Epic item API returned 401 in discovery"}
    for name in ("gog", "epic"):
        data = fetch(inputs[f"{name}.cover"], 2097152, evidence)
        (output / f"{name}.image").write_bytes(data)
        assert data.startswith((b"\xff\xd8\xff", b"\x89PNG\r\n\x1a\n", b"RIFF"))
        if data.startswith(b"RIFF"):
            assert data[8:12] == b"WEBP"
        image = Image.open(io.BytesIO(data))
        assert image.format in ("JPEG", "PNG", "WEBP")
        width, height = image.size
        assert min(width, height) >= 64 and max(width, height) <= 4096 and width * height <= 4194304
        # Match only the Android decoder's size-selection rule. Pillow's decoded/resized pixels
        # are host evidence, explicitly not a claim of BitmapFactory pixel parity.
        sample = 1
        while width // sample > 512 or height // sample > 768:
            sample *= 2
        rgba = image.convert("RGBA")
        if sample != 1:
            rgba = rgba.resize((width // sample, height // sample), Image.Resampling.BOX)
        with (output / f"{name}.argb").open("wb") as stream:
            stream.write(struct.pack(">ii", *rgba.size))
            pixels = rgba.get_flattened_data() if hasattr(rgba, "get_flattened_data") else rgba.getdata()
            for r, g, b, a in pixels:
                stream.write(struct.pack(">I", (a << 24) | (r << 16) | (g << 8) | b))
        selected[f"{name}_image"] = {"encoded_sha256": sha(data), "format": image.format,
                                      "original_dimensions": [width, height], "sample": sample,
                                      "host_pixel_dimensions": list(rgba.size), "decoder": "Pillow " + Image.__version__,
                                      "argb_sha256": sha((output / f"{name}.argb").read_bytes())}
    (output / "acquisition.json").write_text(json.dumps({"selected_metadata": selected, "requests": evidence}, indent=2), encoding="utf-8")
    return selected


def acquire_display(output, selected, capture, rectangles):
    source = capture.read_bytes()
    screenshot = Image.open(io.BytesIO(source)).convert("RGBA")
    assert len(rectangles) == 2
    crops = []
    for name, raw in zip(("gog", "epic"), rectangles):
        rect = tuple(map(int, raw.split(",")))
        assert len(rect) == 4
        left, top, right, bottom = rect
        assert 0 <= left < right <= screenshot.width and 0 <= top < bottom <= screenshot.height
        rgba = screenshot.crop(rect)
        assert min(rgba.size) >= 64 and rgba.width * rgba.height <= 4194304
        encoded = io.BytesIO()
        rgba.save(encoded, format="PNG")
        data = encoded.getvalue()
        (output / f"{name}.image").write_bytes(data)
        with (output / f"{name}.argb").open("wb") as stream:
            stream.write(struct.pack(">ii", *rgba.size))
            pixels = rgba.get_flattened_data() if hasattr(rgba, "get_flattened_data") else rgba.getdata()
            for r, g, b, a in pixels:
                stream.write(struct.pack(">I", (a << 24) | (r << 16) | (g << 8) | b))
        selected[f"{name}_image"] = {"encoded_sha256": sha(data), "format": "PNG",
                                      "original_dimensions": list(rgba.size), "sample": 1,
                                      "host_pixel_dimensions": list(rgba.size), "decoder": "Pillow " + Image.__version__,
                                      "argb_sha256": sha((output / f"{name}.argb").read_bytes())}
        selected["inputs"][f"{name}.cover"] = f"host-capture:{name}"
        crops.append({"source": name, "rect": list(rect), "displayed_asset_url": None,
                      "includes_card_overlays": True, "cropped_png_sha256": sha(data)})
    selected["inputs"]["comparison.mode"] = "displayed-rectangles"
    selected["display_capture"] = {"source_path": str(capture), "source_sha256": sha(source),
                                    "dimensions": list(screenshot.size), "crops": crops,
                                    "authority": "existing stopped-session capture; no new Android action; asset URLs not established"}
    return selected


def acquire_rendered(output, selected, assets):
    evidence = []
    for name, path in zip(("gog", "epic"), assets):
        source = path.read_bytes()
        image = Image.open(io.BytesIO(source)).convert("RGBA")
        rgba = ImageOps.fit(image, (460, 215), method=Image.Resampling.LANCZOS, centering=(0.5, 0.5))
        encoded = io.BytesIO()
        rgba.save(encoded, format="PNG")
        data = encoded.getvalue()
        (output / f"{name}.image").write_bytes(data)
        with (output / f"{name}.argb").open("wb") as stream:
            stream.write(struct.pack(">ii", *rgba.size))
            pixels = rgba.get_flattened_data() if hasattr(rgba, "get_flattened_data") else rgba.getdata()
            for r, g, b, a in pixels:
                stream.write(struct.pack(">I", (a << 24) | (r << 16) | (g << 8) | b))
        selected[f"{name}_image"] = {"encoded_sha256": sha(data), "format": "PNG",
                                      "original_dimensions": list(image.size), "sample": None,
                                      "host_pixel_dimensions": list(rgba.size), "decoder": "Pillow " + Image.__version__,
                                      "argb_sha256": sha((output / f"{name}.argb").read_bytes())}
        selected["inputs"][f"{name}.cover"] = f"host-rendered:{name}"
        evidence.append({"source": name, "asset_path": str(path), "asset_sha256": sha(source),
                         "asset_dimensions": list(image.size), "viewport": [460, 215],
                         "content_scale": "centered Crop", "grid_hero_scale": 1.0, "overlays_included": False})
    selected["inputs"]["comparison.mode"] = "displayed-rectangles"
    selected["rendered_asset_comparison"] = {"assets": evidence,
        "authority": "host reproduction of 460:215 centered ContentScale.Crop, not Android renderer parity or exact installed asset-URL proof"}
    return selected


def artifact(cache, group, name, version):
    matches = list((cache / group / name / version).glob(f"*/{name}-{version}.jar"))
    if len(matches) != 1:
        raise RuntimeError(f"Need exactly one cached {group}:{name}:{version}; no download/build fallback")
    return matches[0]


def run_command(command, output, label):
    (output / f"{label}-command.json").write_text(json.dumps(command, indent=2), encoding="utf-8")
    started = datetime.now(timezone.utc).isoformat()
    result = subprocess.run(command, cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180)
    (output / f"{label}.log").write_text(result.stdout, encoding="utf-8")
    (output / f"{label}-exit.json").write_text(json.dumps({"started_utc": started, "ended_utc": datetime.now(timezone.utc).isoformat(), "exit": result.returncode}), encoding="utf-8")
    if result.returncode:
        raise RuntimeError(f"{label} failed ({result.returncode}); see {output / (label + '.log')}")
    return result.stdout


def run(output, selected, java, cache, require_merge=False):
    inputs = selected["inputs"]
    # Properties.load defaults to ISO-8859-1: escape every non-ASCII character.
    def escape(value):
        return str(value).replace("\\", "\\\\").encode("unicode_escape").decode("ascii").replace("\\x", "\\u00")
    (output / "inputs.properties").write_text("\n".join(f"{k}={escape(v)}" for k, v in inputs.items()) + "\n", encoding="ascii")
    kotlin = lambda name, version="2.1.21": artifact(cache, "org.jetbrains.kotlin", name, version)
    stdlib = kotlin("kotlin-stdlib")
    compiler = [kotlin("kotlin-compiler-embeddable"), stdlib, kotlin("kotlin-script-runtime"),
                kotlin("kotlin-reflect", "1.6.10"), kotlin("kotlin-daemon-embeddable"),
                artifact(cache, "org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
                artifact(cache, "org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.8.0"),
                artifact(cache, "org.jetbrains", "annotations", "13.0")]
    app_jar = ROOT / "app/build/intermediates/compile_app_classes_jar/legacyDebug/bundleLegacyDebugClassesToCompileJar/classes.jar"
    if not app_jar.is_file():
        raise RuntimeError("Existing app classes.jar required for support DTO types; POC will not start an Android build")
    dependencies = [stdlib, app_jar, artifact(cache, "com.squareup.okhttp3", "okhttp-jvm", "5.1.0"),
                    artifact(cache, "com.squareup.okio", "okio-jvm", "3.16.0")]
    source_dir = output / "production-source"
    source_dir.mkdir()
    manifest = {}
    frozen = []
    for relative in SOURCES:
        data = (ROOT / relative).read_bytes()
        target = source_dir / Path(relative).name
        target.write_bytes(data)
        manifest[relative] = sha(data)
        frozen.append(target)
    bridge = source_dir / "DredgeHostPoc.kt"
    bridge.write_bytes((HERE / "DredgeHostPoc.kt").read_bytes())
    frozen.append(bridge)
    compiled = output / "host-policy.jar"
    provenance = {"source_head": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
                  "actual_production_sources": manifest, "bridge_sha256": sha(bridge.read_bytes()),
                  "dependencies": {str(p): sha(p.read_bytes()) for p in set(compiler + dependencies)},
                  "profile": {"compiler_heap": "512m", "runtime_heap": "512m", "jvm_target": "17", "gradle_invoked": False},
                  "app_jar_scope": "support GameSource enum and nullable CanonicalGamePreferenceEntity type only; policy/identity/models freshly source-compiled"}
    (output / "provenance.json").write_text(json.dumps(provenance, indent=2), encoding="utf-8")
    compile_command = [str(java), "-Xmx512m", "-cp", os.pathsep.join(map(str, compiler)),
                       "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect", "-jvm-target", "17",
                       "-classpath", os.pathsep.join(map(str, dependencies)), "-d", str(compiled), *map(str, frozen)]
    run_command(compile_command, output, "compile")
    runtime = [str(java), "-Xmx512m", "-cp", os.pathsep.join(map(str, [compiled, *dependencies])),
               "app.gamenative.library.canonical.DredgeHostPoc", str(output)]
    text = run_command(runtime, output, "poc")
    assert all(sha((ROOT / p).read_bytes()) == h for p, h in manifest.items()), "Production sources changed during POC"
    report = json.loads(text)
    assert report == json.loads((output / "result.json").read_text())
    print(json.dumps({"output": str(output), "result": report}, indent=2))
    visual(output, report, selected)
    if require_merge:
        assert len(report["native_public_metadata_result"]) == 1, (
            f"DREDGE merge criterion FAILED: {len(report['native_public_metadata_result'])} entries; "
            f"pHash distance {report['hash_distance']}, limit {report['max_distance']}, "
            f"artwork corroborates={report['artwork_corroborates']}"
        )


def visual(output, result, selected):
    def image(name):
        return "data:image/" + selected[f"{name}_image"]["format"].lower() + ";base64," + base64.b64encode((output / f"{name}.image").read_bytes()).decode()
    def cards(values):
        return "".join("<article><h3>" + html.escape(card["title"]) + "</h3><ul>" + "".join(
            "<li>" + html.escape(copy["source"] + ": " + copy["public_stable_id"]) + "</li>" for copy in card["copies"]) + "</ul></article>" for card in values)
    displayed = result["comparison_mode"] == "displayed-rectangles"
    description = ("The two input assets adapted to the card's 460:215 centered crop, without badges/text/gradients; host geometry reproduction, not exact installed asset-URL proof."
                   if "rendered_asset_comparison" in selected else
                   "The actual small rectangular cards cropped from the existing stopped-session capture, including UI overlays. Their asset URLs are not established; no new Android access."
                   if displayed else "Native original portrait artwork acquired from public storefront metadata.")
    left_label = "GOG displayed rectangle" if displayed else "GOG original vertical cover"
    right_label = "Epic displayed rectangle" if displayed else "Epic executable-item DieselGameBoxTall"
    document = f"""<!doctype html><meta charset="utf-8"><title>DREDGE laptop POC</title>
    <style>body{{font:16px system-ui;max-width:1100px;margin:30px auto;background:#181b22;color:#eee}}section{{display:flex;gap:25px}}article{{background:#292e39;padding:15px;border-radius:10px;overflow-wrap:anywhere;flex:1}}img{{max-height:330px;max-width:100%}}pre{{white-space:pre-wrap}}a{{color:#9cd0ff}}</style>
    <h1>DREDGE — actual Kotlin laptop POC</h1><p>Synthetic host cards, real public storefront identities. {html.escape(description)} No account/device/APK access or integrated-app acceptance.</p>
    <section><article><h2>{left_label}</h2><img src="{image('gog')}"></article><article><h2>{right_label}</h2><img src="{image('epic')}"></article></section>
    <p>Actual production pHash distance: <strong>{result['hash_distance']} / maximum {result['max_distance']}</strong>. Artwork corroborates: {result['artwork_corroborates']}.</p>
    <h2>Public native-shaped metadata: {len(result['native_public_metadata_result'])} presentation entries</h2>
    <p>The anonymously acquired GOG product JSON omits developers; the existing native parser's empty-field behavior is represented. This does not establish the installed GOG row's developer field.</p>
    <section>{cards(result['native_public_metadata_result'])}</section>
    <h2>With GOG GamesDB's known developer: {len(result['gamesdb_enriched_metadata_result'])} presentation entries</h2>
    <p>GamesDB says Black Salt Games; Epic catalog says Team17 Digital Ltd. The unchanged policy treats their nonempty disjoint developer keys as a veto.</p>
    <section>{cards(result['gamesdb_enriched_metadata_result'])}</section>
    <h2>Measured result and safeguards</h2><pre>{html.escape(json.dumps(result, indent=2))}</pre>
    <p>Public inputs: <a href="https://gamesdb.gog.com/platforms/gog/external_releases/{GOG_ID}">GOG GamesDB</a> · <a href="https://api.egdata.app/items/{EPIC_ITEM}">Epic item mirror</a>. Decoder: Pillow, not Android BitmapFactory.</p>"""
    (output / "report.html").write_text(document, encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path, help="New host evidence directory (never overwritten)")
    parser.add_argument("--inputs", type=Path, help="Reuse a completed acquisition directory without network")
    parser.add_argument("--display-capture", type=Path, help="Existing host screenshot; no device access")
    parser.add_argument("--rectangles", nargs=2, help="GOG then Epic pixel rectangles: left,top,right,bottom")
    parser.add_argument("--render-assets", type=Path, nargs=2, help="GOG then Epic local artwork, adapted to the grid's centered 460:215 crop")
    parser.add_argument("--require-merge", action="store_true", help="Fail unless the real pair produces one family (controls alone never pass this criterion)")
    parser.add_argument("--java", type=Path, default=Path("C:/Program Files/Zulu/zulu-21/bin/java.exe"))
    parser.add_argument("--cache", type=Path, default=Path.home() / ".gradle/caches/modules-2/files-2.1")
    args = parser.parse_args()
    if args.display_capture and (not args.inputs or not args.rectangles or args.render_assets):
        parser.error("--display-capture requires --inputs and two --rectangles; cannot combine with --render-assets")
    if args.render_assets and not args.inputs:
        parser.error("--render-assets requires --inputs for the separately acquired public identities")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    if args.inputs:
        acquisition = json.loads((args.inputs / "acquisition.json").read_text(encoding="utf-8"))
        selected = acquisition["selected_metadata"]
        if args.display_capture:
            selected = acquire_display(output, selected, args.display_capture, args.rectangles)
            acquisition["selected_metadata"] = selected
        elif args.render_assets:
            selected = acquire_rendered(output, selected, args.render_assets)
            acquisition["selected_metadata"] = selected
        else:
            for name in ("gog", "epic"):
                for extension, hash_key in (("image", "encoded_sha256"), ("argb", "argb_sha256")):
                    data = (args.inputs / f"{name}.{extension}").read_bytes()
                    assert sha(data) == selected[f"{name}_image"][hash_key]
                    (output / f"{name}.{extension}").write_bytes(data)
        (output / "acquisition.json").write_text(json.dumps(acquisition, indent=2), encoding="utf-8")
    else:
        selected = acquire(output)
    run(output, selected, args.java, args.cache, args.require_merge)
