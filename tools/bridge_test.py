#!/usr/bin/env python3
"""Experimenter-side test of `hc bridge`: a stone pad in the sky, blocks handed over by RCON, then the agent bridges
out over nothing and we check every cell, that it never fell, how fast it went and which blocks it used.

  python3 tools/bridge_test.py            all scenarios that fit this mode (cheat or honest)
  python3 tools/bridge_test.py fast up    just these
"""
import os, json, re, sys, time, urllib.request
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rcon import run as rcon
import ports as _ports
_P = _ports.get(); A = f"http://127.0.0.1:{_P['api']}"
CHEAT = os.path.exists(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "run", "cheat-mode"))

def get(path):
    with urllib.request.urlopen(A + path, timeout=30) as r: return json.load(r)
def post(obj):
    req = urllib.request.Request(A + "/act", data=json.dumps(obj).encode(), method="POST")
    with urllib.request.urlopen(req, timeout=None) as r: return json.load(r)
def settle(ticks=20): post({"type": "wait", "wait": ticks, "resume": True})
def block(x, y, z):
    out = "".join(rcon([f"execute if block {x} {y} {z} minecraft:air"]))
    return "air" if "passed" in out.lower() else "solid"

X0, Y0, Z0 = 2000, 180, 2000   # far from spawn and from verify.py's arena: open sky
R = []
def check(name, ok, detail): R.append((name, ok)); print(("PASS " if ok else "FAIL ") + name + " — " + detail, flush=True)

def scene(give):
    rcon([f"forceload add {X0 - 16} {Z0 - 32} {X0 + 96} {Z0 + 32}"] + [f"fill {x} {Y0 - 4} {Z0 - 3} {x + 24} {Y0 + 40} {Z0 + 3} air" for x in range(X0 - 8, X0 + 90, 25)] + [
          f"fill {X0 - 2} {Y0} {Z0 - 1} {X0} {Y0} {Z0 + 1} stone", "clear Agent", "effect give Agent saturation 30 255 true",
          "effect give Agent instant_health 1 10 true", "time set day", "gamerule spawn_mobs false", "kill @e[type=!player]",
          f"tp Agent {X0 + 0.5} {Y0 + 1} {Z0 + 0.5} -90 0"] + [f"give Agent {b} {n}" for b, n in give])
    settle(30)

def bridge(n, blocks, **kw):
    o = {"type": "bridge", "dir": "east", "n": n, "blocks": blocks, "wait": 3000, "resume": True, "debug": True}; o.update(kw)
    r = post(o)
    res = r.get("observation", {}).get("control", {}).get("last_result", r.get("result"))
    if r.get("result") != "ok": res = r.get("result")
    res = res.split(" -> ", 1)[-1]
    print("   ", res, flush=True)
    return res, r.get("observation", {}).get("self", {})

def cells_ok(cells):
    bad = [c for c in cells if block(*c) != "solid"]
    return not bad, (f"{len(cells)} cells all solid" if not bad else f"missing {bad[:5]}")

def speed(res):
    m = re.search(r"([0-9.]+) m/s", res or ""); return float(m.group(1)) if m else 0.0

def used(res, b):
    m = re.search(b + r"×(\d+)", res or ""); return int(m.group(1)) if m else 0

def flat(mode, n=40, min_speed=0.0):
    scene([("cobblestone", 25), ("dirt", 64)])
    res, me = bridge(n, ["cobblestone", "dirt"], mode=mode)
    ok, d = cells_ok([(X0 + i, Y0, Z0) for i in range(1, n + 1)])
    check(f"{mode}: {n} flat cells", ok and res.startswith("built"), d)
    check(f"{mode}: didn't fall", me.get("pos", [0, 0])[1] >= Y0 + 0.9, f"standing at {me.get('pos')}")
    if n > 25: check(f"{mode}: cobblestone first, then dirt", used(res, "cobblestone") == 25 and used(res, "dirt") == n - 25, res.split(" — ")[0] if res else "?")
    check(f"{mode}: speed ≥ {min_speed} m/s", speed(res) >= min_speed, f"{speed(res)} m/s")

def up(run, n=12):
    scene([("cobblestone", 64)])
    res, me = bridge(n, ["cobblestone"], run=run)
    want = []
    y = Y0
    for i in range(1, n + 1):
        L = Y0 + i // run
        if L > y: want.append((X0 + i, y, Z0))
        want.append((X0 + i, L, Z0)); y = L
    ok, d = cells_ok(want)
    check(f"up{run}: {n} columns", ok and res.startswith("built"), d)
    check(f"up{run}: on top at the end", me.get("pos", [0, 0])[1] >= Y0 + 1 + n // run - 0.1, f"standing at {me.get('pos')}")
    print(f"    up{run}: {speed(res)} m/s along", flush=True)

def bag():   # hotbar full of other things: the blocks have to come up from the bag (and the fallback after them)
    junk = ["stone_sword", "stone_pickaxe", "stone_axe", "stone_shovel", "bread", "torch", "oak_planks", "bucket", "compass"]
    scene([(j, 1) for j in junk] + [("cobblestone", 8), ("dirt", 30)])
    res, me = bridge(20, ["cobblestone", "dirt"], mode="walk")
    ok, d = cells_ok([(X0 + i, Y0, Z0) for i in range(1, 21)])
    check("bag: blocks fetched from the bag", ok and res.startswith("built") and used(res, "cobblestone") == 8 and used(res, "dirt") == 12, res[:100])
    inv = {i["item"] for i in get("/observe")["self"]["inventory"]}
    check("bag: nothing of mine lost on the way", all(j in inv for j in junk if j != "oak_planks") , f"inventory {sorted(inv)}")

def short():   # runs out: plan cut to what I carry, stops on the last block instead of walking off
    scene([("cobblestone", 10)])
    res, me = bridge(30, ["cobblestone"])
    check("short: stops where the blocks run out", res.startswith("built 10 ") and "enough blocks for 10" in res, res[:90])
    check("short: still on the bridge", me.get("pos", [0, 0])[1] >= Y0 + 0.9, f"at {me.get('pos')}")

if __name__ == "__main__":
    want = sys.argv[1:] or (["fast", "walk", "safe", "up", "up2", "short", "bag"] if CHEAT else ["walk", "safe", "up", "short", "bag", "fastrefused"])
    if get("/observe")["self"].get("dead"): post({"type": "respawn"}); time.sleep(3)
    for w in want:
        print(f"--- {w}", flush=True)
        if w == "fast": flat("fast", 60, 6.0)
        elif w == "walk": flat("walk", 40, 3.5 if CHEAT else 2.0)
        elif w == "safe": flat("safe", 12, 1.0)
        elif w == "up": up(1)
        elif w == "up2": up(2, 16)
        elif w == "short": short()
        elif w == "bag": bag()
        elif w == "fastrefused":
            scene([("cobblestone", 20)]); res, _ = bridge(10, ["cobblestone"], mode="fast")
            check("honest: fast refused", "refused" in (res or ""), res[:80])
    print(f"\n{sum(ok for _, ok in R)}/{len(R)} passed")
