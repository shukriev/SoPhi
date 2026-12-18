"""Checks a pty transcript of the interactive console: console.py <transcript> [--plan] [--status]. Exit 0 = pass."""
import re, sys, unicodedata

def columns(l):
    return sum(0 if unicodedata.combining(c) else 2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in l)

def fail(msg):
    print("console.py: " + msg); sys.exit(1)

args = [a for a in sys.argv[1:] if not a.startswith("--")]
flags = {a for a in sys.argv[1:] if a.startswith("--")}
try:
    raw = open(args[0], encoding="utf-8", errors="replace").read()
except OSError as e:
    fail(str(e))
ESC = r"\x1b\[[0-9;?]*[A-Za-z]|\x1b\][^\x07\x1b]*(\x07|\x1b\\)|\x1b[=>]"
# JLine draws the pinned status bar only inside ESC 7 ... ESC 8 (diff-only): take those spans out first; they are not blocks.
spans = re.findall(r"\x1b7(.*?)\x1b8", raw, re.S)
bar_text = re.sub(ESC, "", "\n".join(spans))
text = re.sub(ESC, "", re.sub(r"\x1b7.*?\x1b8", "", raw, flags=re.S)).replace("\r", "")
lines = text.split("\n")

if "you ›" not in text: fail("no 'you ›' prompt")
if not any(re.match(r"^[✓✗] \S+", l) and "→" in nxt for l, nxt in zip(lines, lines[1:])): fail("no tool row followed by a → line")
if not any(l.startswith("● ") for l in lines): fail("no '● ' block header")
bars = [l for l in lines if l.startswith("┃")]
for key in "AD":  # an option row: bar, optional space, then [A] or a painted ' A ' (colour stripped), then a label
    if not any(re.match(r"┃ (\[%s\]| %s ) ?\S" % (key, key), l) for l in bars): fail("no option %s row in the block" % key)
for ch in text:
    c = ord(ch)
    if (0x1F300 <= c <= 0x1FAFF or 0x2600 <= c <= 0x27BF) and ch not in "✓✗": fail("emoji/symbol U+%04X" % c)
for l in lines:
    if columns(l) > 112 and not l.startswith(("you ›", "┃")):    # the echoed turn is the user's own line; ┃ rows stay uncut (a full command)
        fail("line wider than 112: %r" % l[:40])
if "--plan" in flags and not (re.search(r"● Plan first ·", text) and re.search(r"\d+ of \d+ changes done", text)):
    fail("no plan block or progress")
if "--status" in flags and not re.search(r"Needs you · permission · .* · /settings", bar_text): fail("no 'Needs you · permission' status bar draw")
