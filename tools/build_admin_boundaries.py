#!/usr/bin/env python3
"""Build the bundled China administrative boundary asset from CTAmap v2.0 GeoPackage files.

Source:
  Cheng, R., Xiao, C., Wang, Y. & Hu, Y. (2026). CTAmap: A continuous vector
  dataset of Chinese administrative divisions from 2000 to 2026 (v2)
  [Data set]. Zenodo. https://doi.org/10.5281/zenodo.22179207 (CC BY 4.0)

Topology-preserving pipeline:
  1. All 2,853 county polygons are cleaned as a coverage (shared gaps/snaps).
  2. Each detail level is simplified with Shapely's Visvalingam-Whyatt coverage
     simplification, which simplifies shared boundary arcs once and keeps
     adjacent counties identical along their common border.
  3. Province and prefecture outlines are dissolved from the simplifed county
     coverage, so every detail level shares the same topology and identifiers.
  4. Coordinates are rounded to 5 decimals *after* simplification and validated
     as a coverage again.

Output container (big-endian header + individually gzip-compressed JSON blocks):
  magic "TVADMIN2" (8 bytes), int32 version, int32 block count,
  repeated: uint16 key length, UTF-8 key, uint32 offset, uint32 length.

Usage:
  pip install geopandas pyogrio shapely numpy
  python3 tools/build_admin_boundaries.py T2026_province.gpkg T2026_county.gpkg \
      app/src/main/assets/admin/china_admin.bin
"""
import gzip
import json
import struct
import sys
import time

import geopandas as gpd
import numpy as np
import shapely
from shapely import coverage_clean, coverage_simplify

MAGIC = b"TVADMIN2"
FORMAT_VERSION = 2
ROUND_DECIMALS = 5

# Detail levels: (key, tolerance in degrees, approximate metres)
LEVELS = [
    ("low", 0.012, 1300),     # national overview
    ("mid", 0.0025, 280),     # provincial / prefecture view
    ("high", 0.0008, 90),     # county / street view
]

COUNTY_FIELDS = ("区划码", "县级", "地名", "省级码", "省级", "地级码", "地级")


def clean_str(v, default=""):
    if v is None:
        return default
    try:
        if v != v:  # NaN
            return default
    except Exception:
        pass
    s = str(v).strip()
    return default if s in ("", "nan", "None") else s


def flatten_polygons(geom):
    if geom is None or geom.is_empty:
        return []
    if geom.geom_type == "Polygon":
        return [geom]
    if geom.geom_type == "MultiPolygon":
        return list(geom.geoms)
    if geom.geom_type == "GeometryCollection":
        out = []
        for g in geom.geoms:
            out.extend(flatten_polygons(g))
        return out
    return []


def round_ring(ring, decimals=ROUND_DECIMALS):
    out = []
    for x, y in ring.coords:
        q = [round(float(x), decimals), round(float(y), decimals)]
        if not out or out[-1] != q:
            out.append(q)
    if out and out[0] != out[-1]:
        out.append(out[0])
    return out


def polygons_to_rings(polys, decimals=ROUND_DECIMALS):
    """Convert shapely polygons to [polygon][ring][[lng,lat],...] (closed rings)."""
    result = []
    for poly in polys:
        rings = []
        for ring in [poly.exterior] + list(poly.interiors):
            coords = round_ring(ring, decimals)
            if len(coords) >= 4:
                rings.append(coords)
        if rings:
            result.append(rings)
    return result


def rings_to_shapely(polygons):
    from shapely.geometry import Polygon
    out = []
    for rings in polygons:
        if not rings:
            continue
        out.append(Polygon(rings[0], rings[1:]))
    return out


def count_spikes(polys, min_edge=0.001, cos_threshold=-0.98):
    """Count interior vertices where the path folds almost straight back (artificial spike)."""
    spikes = 0
    total = 0
    for poly in polys:
        if poly is None or poly.is_empty:
            continue
        for ring in [poly.exterior] + list(poly.interiors):
            coords = list(ring.coords)
            if len(coords) < 5:
                continue
            # drop closing duplicate for indexing
            if coords[0] == coords[-1]:
                coords = coords[:-1]
            n = len(coords)
            for i in range(n):
                ax, ay = coords[i - 1]
                bx, by = coords[i]
                cx, cy = coords[(i + 1) % n]
                ux, uy = ax - bx, ay - by  # from vertex to previous
                vx, vy = cx - bx, cy - by  # from vertex to next
                lu = (ux * ux + uy * uy) ** 0.5
                lv = (vx * vx + vy * vy) ** 0.5
                total += 1
                if lu < min_edge or lv < min_edge:
                    continue
                cos = (ux * vx + uy * vy) / (lu * lv)
                if cos < cos_threshold:
                    spikes += 1
    return spikes, total


def round_bounds(b, decimals=6):
    return [round(b[0], decimals), round(b[1], decimals), round(b[2], decimals), round(b[3], decimals)]


def js(block):
    return gzip.compress(json.dumps(block, ensure_ascii=False, separators=(",", ":")).encode("utf-8"), 9)


def main():
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    province_path, county_path, output_path = sys.argv[1:4]
    t0 = time.time()

    provinces_gdf = gpd.read_file(province_path)
    counties_gdf = gpd.read_file(county_path)

    # --- metadata ---------------------------------------------------------
    provinces_meta = []
    province_bounds = {}
    province_types = {}
    for _, row in provinces_gdf.iterrows():
        code = clean_str(row.get("省级码"))
        name = clean_str(row.get("省"))
        ptype = clean_str(row.get("省类型"))
        if not code or not name:
            continue
        provinces_meta.append({"c": code, "n": name, "t": ptype})
        province_types[code] = ptype
        if row.geometry is not None and not row.geometry.is_empty:
            province_bounds[code] = round_bounds(row.geometry.bounds)

    rows = []
    seen = set()
    for _, row in counties_gdf.iterrows():
        code = clean_str(row.get(COUNTY_FIELDS[0]))
        if not code or code == "0" or code in seen:
            continue
        county_name = clean_str(row.get("县级"))
        if not county_name or county_name == "不统计":
            county_name = clean_str(row.get("地名"))
        province_code = clean_str(row.get("省级码"))
        province_name = clean_str(row.get("省级"), "其他")
        if province_name == "不统计":
            province_name = "其他"
        pref_code = clean_str(row.get("地级码"), "0")
        pref_name = clean_str(row.get("地级"))
        if pref_name == "不统计":
            pref_name = ""
        geom = row.geometry
        if geom is None or geom.is_empty or not county_name:
            continue
        seen.add(code)
        rows.append({
            "c": code, "n": county_name, "p": province_name, "pc": province_code,
            "g": pref_code if pref_name else "0", "gn": pref_name,
            "geom": geom,
        })
    print(f"loaded counties={len(rows)} provinces={len(provinces_meta)}")

    # Province type governs bright-theme display level:
    #   municipalities / SARs -> county-level features
    #   provinces / autonomous regions -> prefecture-level features, with
    #   province-directly-administered counties kept as county features.
    for r in rows:
        ptype = province_types.get(r["pc"], "省")
        r["brightCounty"] = ptype in ("直辖市", "特别行政区") or r["g"] == "0"
        r["bnd"] = round_bounds(r["geom"].bounds)

    # Prefecture list: only counties inside regular provinces/autonomous regions
    # whose prefecture code is not 0.
    pref_index = {}
    prefs = []
    for i, r in enumerate(rows):
        if r["brightCounty"]:
            continue
        key = r["g"]
        if key not in pref_index:
            pref_index[key] = len(prefs)
            gb = r["geom"].bounds
            prefs.append({
                "c": key, "n": r["gn"], "p": r["p"], "pc": r["pc"],
                "bnd": round_bounds(gb), "_members": [i],
            })
        else:
            pf = prefs[pref_index[key]]
            minx, miny, maxx, maxy = pf["bnd"]
            b = r["geom"].bounds
            pf["bnd"] = round_bounds([min(minx, b[0]), min(miny, b[1]), max(maxx, b[2]), max(maxy, b[3])])
            pf["_members"].append(i)
    print(f"prefectures={len(prefs)} bright_counties={sum(1 for r in rows if r['brightCounty'])}")

    # --- decompose source county polygons ---------------------------------
    source_polys = []
    owner = []
    for i, r in enumerate(rows):
        for p in flatten_polygons(r["geom"]):
            if p.is_empty or p.area <= 0:
                continue
            source_polys.append(p)
            owner.append(i)
    print(f"source county polygons={len(source_polys)}")

    # --- coverage clean: make all shared borders/snaps consistent ---------
    tc = time.time()
    clean = coverage_clean(np.array(source_polys, dtype=object), gap_width=0.0005, snapping_distance=0.00001)
    clean_valid = bool(shapely.coverage_is_valid(clean))
    print(f"coverage_clean: {time.time() - tc:.1f}s valid={clean_valid} empty={sum(1 for p in clean if p is None or p.is_empty)}")
    if not clean_valid:
        raise SystemExit("coverage_clean did not produce a valid coverage")

    county_geoms = {k: [[] for _ in rows] for k, _, _ in LEVELS}
    pref_geoms = {k: [[] for _ in prefs] for k, _, _ in LEVELS}
    prov_geoms = {k: [[] for _ in provinces_meta] for k, _, _ in LEVELS}
    prov_index = {p["c"]: i for i, p in enumerate(provinces_meta)}
    level_reports = []

    for key, tol, meters in LEVELS:
        ts = time.time()
        simp = coverage_simplify(clean, tolerance=tol)
        # Map each simplified polygon back to its owning county.
        by_county = {k: [] for k in [key]}
        per_county = [[] for _ in rows]
        for p, oi in zip(simp, owner):
            if p is None or p.is_empty:
                continue
            for sub in flatten_polygons(p):
                if sub.is_empty:
                    continue
                per_county[oi].append(sub)
        # Round and validate every county polygon.
        rounded_county_polys = []
        invalid_rounded = 0
        empty_counties = 0
        for i, polys in enumerate(per_county):
            rings = polygons_to_rings(polys)
            county_geoms[key][i] = rings
            if not rings:
                empty_counties += 1
            rp = rings_to_shapely(rings)
            for g in rp:
                if not g.is_valid:
                    invalid_rounded += 1
                rounded_county_polys.append(g)

        # Re-check the rounded county coverage for overlaps/gaps after rounding.
        cov_roundtrip = bool(shapely.coverage_is_valid(np.array(rounded_county_polys, dtype=object)))

        # Dissolve prefectures from the rounded county polygons (shared edges
        # are identical, so no slivers should be introduced).
        from shapely import union_all
        for pi, pf in enumerate(prefs):
            members = [g for ci in pf["_members"] for g in rings_to_shapely(county_geoms[key][ci])]
            geom = union_all(members)
            polys = flatten_polygons(geom)
            pref_geoms[key][pi] = polygons_to_rings(polys)
        # Dissolve provinces.
        by_prov = {}
        for ci, r in enumerate(rows):
            by_prov.setdefault(r["pc"], []).extend(rings_to_shapely(county_geoms[key][ci]))
        for p in provinces_meta:
            members = by_prov.get(p["c"], [])
            geom = union_all(members) if members else None
            polys = flatten_polygons(geom)
            prov_geoms[key][prov_index[p["c"]]] = polygons_to_rings(polys)

        # Metrics
        all_county_polys = [g for g in rounded_county_polys]
        invalid_simp = sum(1 for p in simp if p is not None and not p.is_empty and not p.is_valid)
        spikes, vertices = count_spikes(all_county_polys)
        area = sum(p.area for p in all_county_polys)
        src_area = sum(p.area for p in source_polys)
        n_polys = len(all_county_polys)
        n_coords = sum(len(ring) for rings in county_geoms[key] for poly in rings for ring in poly)
        print(
            f"level={key} tol={tol} (~{meters}m) {time.time() - ts:.1f}s "
            f"coords={n_coords} polys={n_polys} empty_counties={empty_counties} "
            f"invalid_simp={invalid_simp} invalid_rounded={invalid_rounded} "
            f"coverage_roundtrip={cov_roundtrip} spikes={spikes}/{vertices} "
            f"area_err={area - src_area:+.5f}"
        )
        if empty_counties or invalid_rounded:
            raise SystemExit(f"{key}: geometry validation failed")
        level_reports.append({
            "key": key, "tolerance": tol, "meters": meters, "coordinates": n_coords,
            "polygons": n_polys, "empty_counties": empty_counties,
            "invalid_simplified": invalid_simp, "invalid_after_rounding": invalid_rounded,
            "coverage_valid_after_rounding": cov_roundtrip, "spikes": spikes,
            "vertices_checked": vertices, "area_error_deg2": round(area - src_area, 5),
        })

    # --- metadata index ---------------------------------------------------
    index = {
        "meta": {
            "source": "CTAmap v2.0 (2026)",
            "countyYear": 2026,
            "license": "CC BY 4.0",
            "doi": "https://doi.org/10.5281/zenodo.22179207",
            "pipeline": "coverage_clean + coverage_simplify (topology preserving shared arcs)",
            "levels": [{"k": k, "tol": t, "m": m} for k, t, m in LEVELS],
        },
        "provinces": [{"c": p["c"], "n": p["n"], "t": p["t"],
                       "bnd": province_bounds.get(p["c"], [0, 0, 0, 0])} for p in provinces_meta],
        "counties": [{
            "c": r["c"], "n": r["n"], "p": r["p"], "pc": r["pc"],
            "g": r["g"], "gn": r["gn"], "b": r["brightCounty"], "bnd": r["bnd"],
        } for r in rows],
        "prefectures": [{
            "c": pf["c"], "n": pf["n"], "p": pf["p"], "pc": pf["pc"],
            "bnd": pf["bnd"],
        } for pf in prefs],
    }

    # --- write container --------------------------------------------------
    blocks = {}
    blocks["index"] = js(index)
    for key, _, _ in LEVELS:
        blocks[f"geom:{key}:county"] = js(county_geoms[key])
        blocks[f"geom:{key}:pref"] = js(pref_geoms[key])
        blocks[f"geom:{key}:prov"] = js(prov_geoms[key])

    keys = list(blocks.keys())
    header_size = len(MAGIC) + 4 + 4 + sum(2 + len(k.encode()) + 8 for k in keys)
    offset = header_size
    entries = []
    for k in keys:
        data = blocks[k]
        entries.append((k, offset, len(data)))
        offset += len(data)

    with open(output_path, "wb") as fh:
        fh.write(MAGIC)
        fh.write(struct.pack(">ii", FORMAT_VERSION, len(keys)))
        for k, off, ln in entries:
            kb = k.encode("utf-8")
            fh.write(struct.pack(">H", len(kb)))
            fh.write(kb)
            fh.write(struct.pack(">II", off, ln))
        for k in keys:
            fh.write(blocks[k])

    total = offset
    print(f"wrote {output_path}: {total / 1e6:.2f}MB total, header={header_size}B, {time.time() - t0:.1f}s")
    for k in keys:
        print(f"  block {k:<24} {len(blocks[k]) / 1e6:.2f}MB gz")

    report = {
        "container_bytes": total,
        "counties": len(rows),
        "prefectures": len(prefs),
        "bright_counties": sum(1 for r in rows if r["brightCounty"]),
        "provinces": len(provinces_meta),
        "coverage_valid_after_clean": clean_valid,
        "levels": level_reports,
        "blocks": {k: len(blocks[k]) for k in keys},
    }
    with open("/tmp/admin_build_report.json", "w", encoding="utf-8") as fh:
        json.dump(report, fh, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()