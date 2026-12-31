#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Build the offline global first-level administrative exploration asset.

Source data:
  Natural Earth 1:10m Admin 1 – States, Provinces (v5.1.1, 2022)
  https://www.naturalearthdata.com/ (public domain)
  Natural Earth 1:10m Admin 0 – Countries (v5.1.1) for country names and
  countries that have no admin-1 features in the source dataset.

Output: app/src/main/assets/admin/global_admin.bin in the TVADMIN2 container
format (same container layout as china_admin.bin, independent block set):
  index, geom:locate, geom:low, geom:mid, geom:high

Design notes:
- Mainland China is intentionally excluded: it is served by CTAmap v2.0 with
  the existing province/prefecture/county hierarchy in china_admin.bin.
- Hong Kong, Macao and Taiwan are kept from Natural Earth admin-1 so Hong
  Kong's 18 districts and Taiwan's 21 county/city divisions are available.
- France is dissolved to its 18 regions (region_cod) and the United Kingdom
  to its 4 constituent countries (gu_a3), matching the configured default
  exploration levels for those countries without changing the source dataset.
- All unit polygons are cleaned and simplified as one topology-preserving
  coverage (shared boundary arcs), so neighbouring units stay consistent.
"""
from __future__ import annotations

import gzip
import io
import json
import os
import struct
import sys
import time
from pathlib import Path

import geopandas as gpd
import numpy as np
import shapely
from shapely import coverage_clean, coverage_is_valid, coverage_simplify

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "app/src/main/assets/admin/global_admin.bin"
NE_DIR = Path("/tmp/ne")
MAGIC = b"TVADMIN2"
HEADER_VERSION = 2
ROUND_DECIMALS = 5
LEVELS = [
    ("locate", 0.015),
    ("low", 0.03),
    ("mid", 0.008),
    ("high", 0.002),
]
# Natural Earth admin-1 for these is already at the desired granularity for
# the configured default exploration level; only group FRA/GBR.
GROUP_BY = {
    "FRA": ("region_cod", "region"),
    "GBR": ("gu_a3", "geonunit"),
}
LEVEL_LABEL = {
    "admin1": "一级行政区",
    "region": "大区",
    "constituent": "构成国",
}


def s(v, default=""):
    if v is None:
        return default
    try:
        if isinstance(v, float) and np.isnan(v):
            return default
    except Exception:
        pass
    return str(v).strip()


def polygons_of(geom):
    if geom is None or geom.is_empty:
        return []
    t = geom.geom_type
    if t == "Polygon":
        return [geom]
    if t == "MultiPolygon":
        return list(geom.geoms)
    if t == "GeometryCollection":
        out = []
        for sub in geom.geoms:
            out += polygons_of(sub)
        return out
    return []


def geom_to_rings(geom, decimals=ROUND_DECIMALS):
    """Serialize a polygonal geometry to [[[lng,lat],...], ...] with rounded coords."""
    out = []
    for poly in polygons_of(geom):
        rings = []
        for ring in [poly.exterior] + list(poly.interiors):
            coords = list(ring.coords)
            if len(coords) < 4:
                continue
            r = []
            for x, y in coords:
                q = [round(float(x), decimals), round(float(y), decimals)]
                if r and r[-1] == q:
                    continue
                r.append(q)
            if len(r) >= 4:
                if r[0] != r[-1]:
                    r.append(r[0])
                rings.append(r)
        if rings:
            out.append(rings)
    return out


def rings_bounds(geom):
    minx, miny, maxx, maxy = geom.bounds
    return [round(minx, 6), round(miny, 6), round(maxx, 6), round(maxy, 6)]


def round_geometry(geom, decimals=ROUND_DECIMALS):
    """Rebuild a geometry from rounded rings and validate it."""
    polys = []
    for poly in polygons_of(geom):
        ext = []
        for x, y in poly.exterior.coords:
            q = (round(float(x), decimals), round(float(y), decimals))
            if not ext or ext[-1] != q:
                ext.append(q)
        if len(ext) < 4:
            continue
        if ext[0] != ext[-1]:
            ext.append(ext[0])
        holes = []
        for ring in poly.interiors:
            h = []
            for x, y in ring.coords:
                q = (round(float(x), decimals), round(float(y), decimals))
                if not h or h[-1] != q:
                    h.append(q)
            if len(h) >= 4:
                if h[0] != h[-1]:
                    h.append(h[0])
                holes.append(h)
        polys.append(shapely.Polygon(ext, holes))
    if not polys:
        return shapely.Polygon()
    return shapely.MultiPolygon(polys) if len(polys) > 1 else polys[0]


def load_source(ne_dir: Path):
    admin1 = ne_dir / "ne_10m_admin_1_states_provinces.shp"
    admin0 = ne_dir / "ne_10m_admin_0_countries.shp"
    if not admin1.exists() or not admin0.exists():
        raise SystemExit(f"Natural Earth shapefiles not found in {ne_dir}")
    return gpd.read_file(admin1), gpd.read_file(admin0)


def build_units(g1, g0):
    c0 = g0.set_index("ADM0_A3")
    countries = {}
    for _, row in g0.iterrows():
        code = s(row["ADM0_A3"])
        if not code:
            continue
        countries[code] = {
            "c": code,
            "zh": s(row.get("NAME_ZH")) or s(row.get("NAME_EN")) or s(row.get("ADMIN")),
            "en": s(row.get("NAME_EN")) or s(row.get("ADMIN")),
            "iso2": s(row.get("ISO_A2")),
        }

    units = []
    seen_ids = set()

    def add_unit(code, source_code, name, name_en, name_zh, native, kind, geom, parent=None):
        if geom is None or geom.is_empty:
            return
        if not geom.is_valid:
            geom = shapely.make_valid(geom)
        geom = shapely.MultiPolygon(polygons_of(geom)) if geom.geom_type != "MultiPolygon" else geom
        # Keep stable IDs based on country code + source administrative code.
        uid = f"G:{code}:{source_code}"
        if uid in seen_ids:
            uid = f"{uid}#2"
        seen_ids.add(uid)
        info = countries.get(code, {"c": code, "zh": code, "en": code})
        units.append({
            "id": uid,
            "country": code,
            "sourceCode": source_code,
            "kind": kind,
            "name": name or name_en or source_code,
            "intlName": name_en or name or source_code,
            "zh": name_zh or "",
            "native": native or name or "",
            "parent": parent or code,
            "countryZh": info["zh"],
            "countryEn": info["en"],
            "geom": geom,
        })

    # Natural Earth admin-1, excluding mainland China (CTAmap handles it).
    for code, x in g1.groupby("adm0_a3", sort=False):
        code = s(code)
        if not code or code == "CHN":
            continue
        if code in GROUP_BY:
            field_code, field_name = GROUP_BY[code]
            kind = "region" if code == "FRA" else "constituent"
            for sc, grp in x.groupby(field_code, sort=False):
                sc = s(sc)
                if not sc:
                    continue
                geom = shapely.union_all(grp.geometry.values)
                name = s(grp[field_name].iloc[0]) or sc
                add_unit(code, sc, name, name, "", name, kind, geom)
        else:
            for _, row in x.iterrows():
                sc = s(row.get("iso_3166_2")).rstrip("~")
                if not sc:
                    sc = s(row.get("adm1_code"))
                if not sc:
                    sc = s(row.get("name_en")) or s(row.get("name"))
                add_unit(
                    code, sc,
                    s(row.get("name")),
                    s(row.get("name_en")),
                    s(row.get("name_zh")),
                    s(row.get("name_local")),
                    "admin1",
                    row.geometry,
                )

    # Countries with no admin-1 records in Natural Earth are not invented;
    # they use the finest reliable available level (the country itself) only
    # if they are not Natural Earth indeterminate/disputed polygons.
    # We deliberately exclude NE's 7 indeterminate areas (BJN/BRI/BRT/CNM/SCR/SER/SPI).
    excluded = {"BJN", "BRI", "BRT", "CNM", "SCR", "SER", "SPI", "CHN"}
    have = {u["country"] for u in units}
    for code, info in countries.items():
        if code in have or code in excluded:
            continue
        row = c0.loc[code]
        geom = row.geometry
        add_unit(code, code, info["en"], info["en"], info["zh"], info["en"], "admin1", geom)
    return units, countries


def main():
    t_start = time.time()
    ne_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else NE_DIR
    g1, g0 = load_source(ne_dir)
    units, countries = build_units(g1, g0)
    print(f"source admin1 features={len(g1)} admin0={len(g0)} -> units={len(units)} countries={len({u['country'] for u in units})}")

    # Clean and simplify as one coverage so shared boundaries stay identical.
    raw = np.array([u["geom"] for u in units], dtype=object)
    tc = time.time()
    clean = coverage_clean(raw, gap_width=0.0005, snapping_distance=0.00001)
    print(f"coverage_clean: {time.time()-tc:.1f}s valid={coverage_is_valid(clean)} empty={sum(1 for g in clean if g is None or g.is_empty)}")
    if not coverage_is_valid(clean):
        raise SystemExit("global coverage_clean did not produce a valid coverage")

    level_geoms = {}
    level_report = []
    for key, tol in LEVELS:
        ts = time.time()
        simp = coverage_simplify(clean, tolerance=tol)
        # Round and validate every unit; keep full geometry (including holes/islands).
        rounded = []
        invalid = 0
        empty = 0
        for g in simp:
            if g is None or g.is_empty:
                empty += 1
                rounded.append(shapely.Polygon())
                continue
            rg = round_geometry(g, ROUND_DECIMALS)
            if not rg.is_valid:
                invalid += 1
            rounded.append(rg)
        cov_ok = bool(coverage_is_valid(np.array(rounded, dtype=object)))
        coords = 0
        for g in rounded:
            for poly in polygons_of(g):
                coords += len(poly.exterior.coords) + sum(len(r.coords) for r in poly.interiors)
        print(f"level {key} tol={tol}: {time.time()-ts:.1f}s valid={cov_ok} invalid={invalid} empty={empty} coords={coords}")
        if invalid or empty or not cov_ok:
            raise SystemExit(f"global level {key} failed validation (invalid={invalid} empty={empty} coverage={cov_ok})")
        level_geoms[key] = rounded
        level_report.append({"key": key, "tolerance": tol, "coordinates": coords, "invalid": invalid, "empty": empty, "coverage_valid": cov_ok})

    # Metadata index
    index = {
        "meta": {
            "source": "Natural Earth 1:10m Admin 1 – States, Provinces",
            "version": "5.1.1 (2022)",
            "license": "Public Domain",
            "url": "https://www.naturalearthdata.com/downloads/10m-cultural-vectors/10m-admin-1-states-provinces/",
            "admin0Source": "Natural Earth 1:10m Admin 0 – Countries v5.1.1 (2022)",
            "admin0License": "Public Domain",
            "pipeline": "coverage_clean + coverage_simplify (topology preserving shared arcs)",
            "coordinateCrs": "EPSG:4326 (WGS84, [lng, lat])",
            "excludedCountriesFromAdmin1": "CHN (handled by CTAmap v2.0 2026 asset); Natural Earth indeterminate areas BJN/BRI/BRT/CNM/SCR/SER/SPI are not countries and are not included",
            "countryGroups": "FRA dissolved to 18 regions (region_cod); GBR dissolved to 4 constituent countries (gu_a3)",
            "levels": [{"k": k, "tol": t} for k, t in LEVELS],
        },
        "countries": [
            {"c": c, "zh": v["zh"], "en": v["en"], "iso2": v.get("iso2", "")}
            for c, v in sorted(countries.items()) if c in {u["country"] for u in units}
        ],
        "units": [
            {
                "i": u["id"],
                "c": u["country"],
                "sc": u["sourceCode"],
                "k": u["kind"],
                "n": u["name"],
                "en": u["intlName"],
                "zh": u["zh"],
                "na": u["native"],
                "p": u["parent"],
                "bnd": rings_bounds(u["geom"]),
                "src": "Natural Earth 1:10m Admin 1 v5.1.1",
                "ver": "5.1.1",
                "lv": LEVEL_LABEL.get(u["kind"], "一级行政区"),
            }
            for u in units
        ],
    }

    blocks = {}
    index_bytes = gzip.compress(json.dumps(index, ensure_ascii=False, separators=(",", ":")).encode("utf-8"), compresslevel=9)
    blocks["index"] = index_bytes
    for key, _ in LEVELS:
        arr = [geom_to_rings(g) for g in level_geoms[key]]
        raw_json = json.dumps(arr, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        blocks[f"geom:{key}"] = gzip.compress(raw_json, compresslevel=9)
        print(f"block geom:{key} raw={len(raw_json)} gz={len(blocks[f'geom:{key}'])}")

    # TVADMIN2 container header
    entries = []
    offset = 8 + 4 + 4
    for key in ["index"] + [f"geom:{k}" for k, _ in LEVELS]:
        kb = key.encode("utf-8")
        offset += 2 + len(kb) + 4 + 4
    for key in ["index"] + [f"geom:{k}" for k, _ in LEVELS]:
        kb = key.encode("utf-8")
        entries.append((key, kb, offset, len(blocks[key])))
        offset += len(blocks[key])
    with open(OUT, "wb") as f:
        f.write(MAGIC)
        f.write(struct.pack(">ii", HEADER_VERSION, len(entries)))
        for key, kb, off, ln in entries:
            f.write(struct.pack(">H", len(kb)))
            f.write(kb)
            f.write(struct.pack(">II", off, ln))
        for key in ["index"] + [f"geom:{k}" for k, _ in LEVELS]:
            f.write(blocks[key])

    report = {
        "container": str(OUT),
        "container_bytes": os.path.getsize(OUT),
        "units": len(units),
        "countries": len({u["country"] for u in units}),
        "blocks": {key: len(blocks[key]) for key in blocks},
        "levels": level_report,
        "sample_country_counts": {
            code: sum(1 for u in units if u["country"] == code)
            for code in ["USA", "JPN", "DEU", "FRA", "AUS", "CAN", "GBR", "HKG", "MAC", "TWN"]
        },
    }
    Path("/tmp/global_build_report.json").write_text(json.dumps(report, ensure_ascii=False, indent=1))
    print(f"written {OUT} ({report['container_bytes']} bytes) in {time.time()-t_start:.1f}s")
    print("sample country counts:", report["sample_country_counts"])


if __name__ == "__main__":
    main()