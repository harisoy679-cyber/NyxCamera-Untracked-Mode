#!/usr/bin/env python3
"""Unduh gambar rasi Stellarium ke app/src/main/assets/skyart. Simpan di tools."""
import json, pathlib, time, urllib.request

BASE = "https://raw.githubusercontent.com/Stellarium/stellarium-skycultures/master/western/"
STARS = "https://raw.githubusercontent.com/ofrohn/d3-celestial/master/data/stars.8.json"
# Dihitung dari lokasi skrip, jadi tidak tergantung direktori kerja.
OUT = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/assets/skyart"


def get(url):
    for attempt in range(1, 4):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                return response.read()
        except Exception as error:
            print(f"Percobaan {attempt}/3 gagal: {url}: {error}", flush=True)
            time.sleep(attempt * 3)
    raise SystemExit(f"GAGAL mengunduh {url}")


OUT.mkdir(parents=True, exist_ok=True)
# HIP -> (RA jam, Dec derajat)
stars = {}
for f in json.loads(get(STARS))["features"]:
    lon, lat = f["geometry"]["coordinates"]
    stars[int(f["id"])] = ((lon % 360) / 15, lat)

rows = []
for item in json.loads(get(BASE + "index.json"))["constellations"]:
    image = item.get("image")
    if not image:
        continue
    anchors = image["anchors"][:3]
    if len(anchors) < 3 or any(a["hip"] not in stars for a in anchors):
        print("Dilewati:", image["file"])
        continue
    name = pathlib.Path(image["file"]).name
    (OUT / name).write_bytes(get(BASE + image["file"]))
    row = [name, *image["size"]]
    for a in anchors:
        row += [*a["pos"], *stars[a["hip"]]]
    rows.append("\t".join(map(str, row)))

if len(rows) < 80:
    raise SystemExit(f"Hanya {len(rows)} gambar (harapan sekitar 85); periksa log di atas.")
(OUT / "anchors.tsv").write_text("\n".join(rows) + "\n")
(OUT / "CREDITS.txt").write_text(
    "Gambar rasi: Johan Meuris (Stellarium), Free Art License - https://artlibre.org\n"
    "Data jangkar: tim Stellarium, CC BY-SA\n"
    "Posisi bintang: d3-celestial (Olaf Frohn), BSD-3\n")
print(len(rows), "gambar tersimpan")
