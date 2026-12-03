import json

PATH = r"d:\考研\reading-clock\data\feature-all-v1.json"

with open(PATH, encoding="utf-8") as handle:
    records = json.load(handle)
ok = [r for r in records if r.get("feature")]

print(f"total={len(records)} ok={len(ok)}")
print("--- anthology=true")
for record in ok:
    feature = record["feature"]
    if feature.get("anthology"):
        print(f"  {feature.get('confidence')}\t{feature.get('length_type')}\t{record['title'][:34]}")

print("--- inconsistent")
for record in ok:
    feature = record["feature"]
    if feature.get("anthology") and feature.get("length_type") not in ("短篇集", "合集"):
        print(f"  true_but_lt\t{record['title'][:34]}\t{feature.get('length_type')}")
    if not feature.get("anthology") and feature.get("length_type") in ("短篇集", "合集"):
        print(f"  lt_but_false\t{record['title'][:34]}\t{feature.get('length_type')}")

print("--- low confidence")
for record in sorted(ok, key=lambda x: x["feature"].get("confidence") or 0):
    confidence = record["feature"].get("confidence") or 0
    if confidence < 0.6:
        intro = "intro" if record["input"]["intro_chars"] else "no-intro"
        print(f"  {confidence}\t{intro}\t{record['title'][:34]}")
