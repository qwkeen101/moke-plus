#!/usr/bin/env python3
"""桌面版量尺：在虚拟屏幕（Xvfb）和软件显卡（lavapipe）里跑真正的安装包，模拟键盘鼠标，直接看屏幕像素计时。

重构前后在同一台机器上用同一条命令各跑一次，再比数字：
  sudo apt install xvfb mesa-vulkan-drivers libgtk-3-0 strace
  python3 desktop_bench.py --bin /opt/nyaterm/nyaterm --out result.json --shots img
约 11 分钟，期间机器上不要干别的，否则数字会偏。
软件显卡比真显卡慢，这些数字只用来前后对比，不代表真实电脑上的绝对速度。
只用 Python 标准库；用临时的家目录，跑完就删，不碰真实数据。
"""
import argparse, glob, json, mmap, os, random, re, shutil, signal, socket, struct, subprocess, sys, tempfile, time, zlib
import statistics as st

ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
ap.add_argument("--bin", required=True, help="桌面版程序文件")
ap.add_argument("--name", default="", help="写进结果里的名字，例如 NyaTerm 2.1.9")
ap.add_argument("--out", default="result.json")
ap.add_argument("--shots", default="", help="截图放哪个目录")
ap.add_argument("--runs", type=int, default=10, help="启动测几次")
ap.add_argument("--repeat", type=int, default=3, help="刷屏相关的每项测几次")
ap.add_argument("--only", default="", help="只测这几项，逗号分开，例如 flood_front,flood_back")
ap.add_argument("--display", type=int, default=97)
ap.add_argument("--xvfb", default=shutil.which("Xvfb") or "")
ap.add_argument("--strace", default=shutil.which("strace") or "")
ap.add_argument("--icd", default=next(iter(sorted(glob.glob("/usr/share/vulkan/icd.d/lvp_icd*.json"))), ""))
ap.add_argument("--lib", default="", help="额外的动态库目录")
ap.add_argument("--data", default="", help="额外的 XDG_DATA_DIRS")
A = ap.parse_args()
W, H = 1440, 900
TMP = tempfile.mkdtemp(prefix="nyabench-")
HZ = os.sysconf("SC_CLK_TCK")
R, LIVE = {}, []


def say(k, v):
    R[k] = v
    print(k, "=>", json.dumps(v, ensure_ascii=False), flush=True)


class FB:
    """Xvfb 把屏幕放在一个文件里，直接读像素。"""
    def __init__(s, path):
        with open(path, "rb") as f: s.m = mmap.mmap(f.fileno(), 0, prot=mmap.PROT_READ)
        h = struct.unpack(">25I", s.m[:100]); s.w, s.h, s.bpl = h[4], h[5], h[12]; s.off = h[0] + h[19] * 12

    def colors(s):
        d = s.m[s.off:s.off + s.bpl * s.h]
        return len({d[i:i + 3] for i in range(0, len(d), 4 * 37)})

    def spot(s, x, y, n=100):
        o = s.off + y * s.bpl + x * 4
        return s.m[o:o + n * 4]

    def png(s, name):
        if not A.shots: return
        d, rows = s.m[s.off:s.off + s.bpl * s.h], bytearray()
        for y in range(s.h):
            r = d[y * s.bpl:y * s.bpl + s.w * 4]; o = bytearray(s.w * 3)
            o[0::3], o[1::3], o[2::3] = r[2::4], r[1::4], r[0::4]; rows += b"\0" + o
        c = lambda t, b: struct.pack(">I", len(b)) + t + b + struct.pack(">I", zlib.crc32(t + b))
        with open(f"{A.shots}/{name}.png", "wb") as f:
            f.write(b"\x89PNG\r\n\x1a\n" + c(b"IHDR", struct.pack(">IIBBBBB", s.w, s.h, 8, 2, 0, 0, 0)) + c(b"IDAT", zlib.compress(bytes(rows), 9)) + c(b"IEND", b""))


class X:
    """最小的 X11 客户端：找窗口、给焦点、用 XTEST 模拟键盘鼠标。"""
    def __init__(s, n):
        s.k = socket.socket(socket.AF_UNIX); s.k.connect(f"/tmp/.X11-unix/X{n}"); s.k.sendall(struct.pack("<BxHHHHxx", 0x6c, 11, 0, 0, 0))
        h = s.rd(8); b = s.rd(struct.unpack("<H", h[6:8])[0] * 4); vl, = struct.unpack("<H", b[16:18]); o = 32 + ((vl + 3) & ~3) + 8 * b[21]; s.root, = struct.unpack("<I", b[o:o + 4])
        q = b"XTEST"; s.k.sendall(struct.pack("<BxHHxx", 98, 2 + (len(q) + 3) // 4, len(q)) + q + b"\0" * (-len(q) % 4)); s.xt = s.rep()[9]

    def rd(s, n):
        b = b""
        while len(b) < n: b += s.k.recv(n - len(b))
        return b

    def rep(s):
        while True:
            h = s.rd(32)
            if h[0] == 1: return h + s.rd(struct.unpack("<I", h[4:8])[0] * 4)
            if h[0] == 0: raise RuntimeError("X error %d" % h[1])

    def fake(s, t, d, x=0, y=0): s.k.sendall(struct.pack("<BBHBBxxII8xhh7xB", s.xt, 2, 9, t, d, 0, s.root if t == 6 else 0, x, y, 0))

    def key(s, c, mods=()):
        for m in mods: s.fake(2, m)
        s.fake(2, c); s.fake(3, c)
        for m in reversed(mods): s.fake(3, m)

    def click(s, x, y): s.fake(6, 0, x, y); time.sleep(.05); s.fake(4, 1); s.fake(5, 1)

    def window(s):
        s.k.sendall(struct.pack("<BxHI", 15, 2, s.root)); r = s.rep(); n, = struct.unpack("<H", r[16:18]); best = None
        for w in struct.unpack(f"<{n}I", r[32:32 + 4 * n]):
            s.k.sendall(struct.pack("<BxHI", 14, 2, w))
            try: x, y, a, b = struct.unpack("<hhHH", s.rep()[12:20])
            except RuntimeError: continue
            if a > 400 and b > 300: best = (w, x, y)
        return best

    def focus(s, w): s.k.sendall(struct.pack("<BBHII", 42, 1, 3, w, 0))


KEYS = dict(zip("abcdefghijklmnopqrstuvwxyz", [38, 56, 54, 40, 26, 41, 42, 43, 31, 44, 45, 46, 58, 57, 32, 33, 24, 27, 39, 28, 30, 55, 25, 53, 29, 52]))
KEYS.update({"3": 12, ".": 60, " ": 65, "\n": 36})


def typ(s):
    for ch in s: x.key(KEYS[ch]); time.sleep(.03)


# 按一次键就把一块 70x6 的色块换一次颜色，用来量“按键到上屏”
LAT = r'''import sys,termios,tty,os
o=termios.tcgetattr(0); tty.setraw(0); n=0; os.write(1,b"\x1b[2J\x1b[?25l"); open(os.path.expanduser("~/lat.ready"),"w").close()
while os.read(0,1)!=b"q":
    n^=1; os.write(1,b"\x1b[3;1H"+(b"\x1b[4%dm"%(7 if n else 0)+b" "*70+b"\x1b[0m\r\n")*6)
termios.tcsetattr(0,termios.TCSADRAIN,o); os.write(1,b"\x1b[?25h\x1b[2J\x1b[H"); os.remove(os.path.expanduser("~/lat.ready"))
'''
# 不停输出彩色文字，并把已经写出的字节数记在 flood.n 里
FLOOD = r'''import os,signal
signal.signal(signal.SIGINT,signal.SIG_DFL)
h=os.path.expanduser("~"); open(h+"/flood.pid","w").write(str(os.getpid())); d=open(h+"/flood.dat","rb").read(); n=0; f=os.open(h+"/flood.n",os.O_RDWR|os.O_CREAT)
while True:
    for i in range(0,len(d),4096): n+=os.write(1,d[i:i+4096]); os.pwrite(f,b"%015d"%n,0)
'''


def env(h):
    e = {"HOME": h, "USER": "bench", "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8", "PATH": "/usr/bin:/bin", "SHELL": "/bin/bash", "DISPLAY": f":{A.display}", "VK_DRIVER_FILES": A.icd, "VK_ICD_FILENAMES": A.icd,
         "XDG_RUNTIME_DIR": h + "/run", "XDG_DATA_DIRS": (A.data + ":" if A.data else "") + "/usr/share", "GSETTINGS_BACKEND": "memory", "NO_AT_BRIDGE": "1"}
    if A.lib: e["LD_LIBRARY_PATH"] = A.lib
    return e


def new_home(name):
    h = f"{TMP}/{name}"; os.makedirs(h + "/run", mode=0o700); open(h + "/.sudo_as_admin_successful", "w").close()
    for f, t in ((".profile", "PS1='bench$ '\n[ -t 0 ] && date +%s.%N >> ~/tabs.log\n"), ("lat.py", LAT), ("flood.py", FLOOD)):
        with open(f"{h}/{f}", "w") as o: o.write(t)
    os.symlink(TMP + "/flood.dat", h + "/flood.dat"); return h


TERM = ("--local", "--shell", "/bin/bash", "--cwd")


def start(h, *args, pre=()):
    p = subprocess.Popen([*pre, A.bin, *args], env=env(h), cwd=h, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True); LIVE.append(p); return p


def stop(p):
    if p.poll() is None: os.killpg(p.pid, signal.SIGTERM)
    try: p.wait(6)
    except subprocess.TimeoutExpired: os.killpg(p.pid, signal.SIGKILL); p.wait()
    LIVE.remove(p); time.sleep(.6)


def open_tab(h): subprocess.run([A.bin, *TERM, h], env=env(h), cwd=h, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)


def terminal(name):
    h = new_home(name); p = start(h, *TERM, h); time.sleep(7); w = x.window(); x.focus(w[0]); x.click(w[1] + 500, w[2] + 300); time.sleep(1); return h, p, w


def flood_stop(h):
    try: os.kill(int(open(h + "/flood.pid").read()), signal.SIGKILL)
    except (OSError, ValueError): pass


def mem(pid):  # MB，按来源分
    g, cur = {}, None
    for l in open(f"/proc/{pid}/smaps"):
        m = re.match(r"[0-9a-f]+-[0-9a-f]+ \S+ \S+ \S+ \d+\s*(.*)", l)
        if m:
            n = m[1].strip(); cur = "程序文件" if n == os.path.realpath(A.bin) else "软件显卡驱动（只有测试环境有）" if "LLVM" in n or "lvp" in n else "其他动态库和文件" if n.startswith("/") else "私有内存"
        elif l.startswith("Rss:"): g[cur] = g.get(cur, 0) + int(l.split()[1]) / 1024
    return {"总共": round(sum(g.values()), 1), **{k: round(v, 1) for k, v in sorted(g.items(), key=lambda i: -i[1])}}


def threads(pid):  # 每类线程累计用掉的 CPU 秒
    r = {}
    for t in os.listdir(f"/proc/{pid}/task"):
        try:
            n = open(f"/proc/{pid}/task/{t}/comm").read().strip(); a = open(f"/proc/{pid}/task/{t}/stat").read().rsplit(")", 1)[1].split()
        except OSError: continue
        n = re.sub(r"[-_ ]?\d+$", "*", n); r[n] = r.get(n, 0) + (int(a[11]) + int(a[12])) / HZ
    return r


def busy(pid, sec):  # 这段时间里各类线程的 CPU 占用
    a, t = threads(pid), time.time(); time.sleep(sec); b, s = threads(pid), time.time() - t
    u = {k: round((b[k] - a.get(k, 0)) / s * 100, 1) for k in b}; return {"合计": round(sum(u.values()), 1), **{k: v for k, v in sorted(u.items(), key=lambda i: -i[1]) if v >= 1}}


def flood_n(h):
    try: return int(open(h + "/flood.n").read() or 0)
    except (OSError, ValueError): return 0


def flowing(pid, h, sec):  # 刷屏程序每秒能写出多少，也就是终端每秒吃掉多少
    n, t = flood_n(h), time.time(); c = busy(pid, sec); return {"MB/s": round((flood_n(h) - n) / 1e6 / (time.time() - t), 2), "CPU%": c}


def summary(v): v = sorted(v); return {"次数": len(v), "中位": round(st.median(v), 1), "p95": round(v[min(len(v) - 1, int(len(v) * .95))], 1), "最小": round(v[0], 1), "最大": round(v[-1], 1)}


def latency(w, h, n):
    typ("python3 lat.py\n"); e = time.time() + 15
    while not os.path.exists(h + "/lat.ready"):
        if time.time() > e: return None
        time.sleep(.05)
    time.sleep(1.2); px, py, out = w[1] + 100, w[2] + 190, []
    for i in range(n + 5):
        b, t = fb.spot(px, py), time.perf_counter(); x.key(KEYS["a"])
        while fb.spot(px, py) == b and time.perf_counter() - t < 5: time.sleep(.0005)
        if i >= 5: out.append((time.perf_counter() - t) * 1000)
        time.sleep(.12 + random.random() * .05)
    x.key(KEYS["q"]); time.sleep(.5); return [round(i, 1) for i in out]


def startup():
    h, rows = new_home("startup"), []
    for i in range(A.runs + 1):
        t = time.time(); p = start(h); win = frame = None
        while time.time() - t < 40 and p.poll() is None and not frame:
            n = fb.colors(); win = win or (time.time() - t if n > 3 else None); frame = time.time() - t if n > 200 else None; time.sleep(.005)
        rows.append(((win or 0) * 1000, (frame or 0) * 1000, sum(threads(p.pid).values()) * 1000)); time.sleep(3)
        if i == A.runs: say("空窗口内存 MB", mem(p.pid)); say("空窗口空闲 CPU%", busy(p.pid, 10)); fb.png("desktop-home")
        stop(p)
    say("第一次启动毫秒（全新数据）", round(rows[0][1])); say("启动：窗口出现毫秒", summary([r[0] for r in rows[1:]])); say("启动：画面完整毫秒", summary([r[1] for r in rows[1:]])); say("启动：用掉的 CPU 毫秒", summary([r[2] for r in rows[1:]]))


def timeline():
    if not A.strace: return
    h = new_home("trace"); p = start(h); time.sleep(6); stop(p); t0 = time.time(); p = start(h, pre=(A.strace, "-f", "--seccomp-bpf", "-ttt", "-e", "trace=openat,connect,execve", "-o", TMP + "/st")); end = None
    while time.time() - t0 < 30 and not end: end = time.time() - t0 if fb.colors() > 200 else None; time.sleep(.005)
    time.sleep(1); stop(p); first = {}
    for l in open(TMP + "/st", errors="replace"):
        m = re.match(r"\d+ (\d+\.\d+) \w+\((.*)", l)
        if not m or "ENOENT" in l: continue
        for k, q in (("打开数据库", r"nyaterm\.redb"), ("读第一个字体", r"\.(ttf|otf|ttc|pcf)"), ("连接屏幕", r"X11-unix"), ("加载显卡驱动", r"lvp_icd|libvulkan_lvp"), ("开始读着色器缓存", r"mesa_shader_cache")):
            if k not in first and re.search(q, m[2]): first[k] = round((float(m[1]) - t0) * 1000)
    say("启动时间线毫秒（带 strace，比平时慢）", {**dict(sorted(first.items(), key=lambda i: i[1])), "画面完整": round((end or 0) * 1000)})


def one_terminal():
    h, p, w = terminal("one"); fb.png("desktop-terminal"); say("1 个终端内存 MB", mem(p.pid)); say("1 个终端空闲 CPU%", busy(p.pid, 15)); say("安静时按键到上屏毫秒", summary(latency(w, h, 60))); stop(p)


def flood_front():
    flow, ctrlc, more = [], [], []
    for i in range(A.repeat):
        h, p, w = terminal(f"flood{i}"); before = mem(p.pid)["私有内存"]; typ("python3 flood.py\n"); time.sleep(5); flow.append(flowing(p.pid, h, 12))
        if i == 0: fb.png("desktop-flood")
        zone = lambda: b"".join(fb.spot(w[1] + 220, y, 200) for y in range(w[2] + 150, w[2] + 560, 40))
        t = last = time.perf_counter(); z = zone(); x.key(KEYS["c"], (37,))
        while time.perf_counter() - last < 3 and time.perf_counter() - t < 90:
            time.sleep(.005); n = zone()
            if n != z: z, last = n, time.perf_counter()
        ctrlc.append(round((last - t) * 1000)); more.append(round(mem(p.pid)["私有内存"] - before, 1)); flood_stop(h); stop(p)
    say("前台刷屏", flow); say("刷屏时按 Ctrl+C 到画面停下毫秒", ctrlc); say("刷屏后多占的私有内存 MB", more)


def flood_new_tab():
    out = []
    for i in range(A.repeat):
        h, p, w = terminal(f"tab{i}"); typ("python3 flood.py\n"); time.sleep(5); old = os.path.getsize(h + "/tabs.log"); t = time.time(); open_tab(h); shell = prompt = None; blank = False
        while time.time() - t < 45 and not prompt:
            if not shell and os.path.getsize(h + "/tabs.log") > old: shell = round(time.time() - t, 2)
            d = fb.spot(w[1] + 59, w[2] + 86, 60); n = len({d[k:k + 3] for k in range(0, 240, 4)}); blank = blank or n == 1
            if blank and n > 1: prompt = round(time.time() - t, 2)
            time.sleep(.02)
        if i == 0: fb.png("desktop-new-tab-while-flood")
        r = {"shell 启动秒": shell, "看见提示符秒（最多等 45）": prompt, "原来的标签 MB/s": flowing(p.pid, h, 5)["MB/s"]}
        if not prompt: r["界面主线程停在"] = open(f"/proc/{p.pid}/wchan").read(); x.click(200, 107); time.sleep(5); r["点回原标签 5 秒后 MB/s"] = flowing(p.pid, h, 5)["MB/s"]
        out.append(r); flood_stop(h); stop(p)
    say("刷屏时新开标签", out)


def flood_back():
    flow, keys = [], []
    for i in range(A.repeat):
        h, p, w = terminal(f"back{i}"); open_tab(h); time.sleep(3); x.click(200, 107); time.sleep(1); x.click(w[1] + 500, w[2] + 300); time.sleep(.5); typ("python3 flood.py\n"); time.sleep(4)
        x.click(380, 107); time.sleep(3); flow.append(flowing(p.pid, h, 8)); x.click(w[1] + 500, w[2] + 300); time.sleep(.5); keys.append(latency(w, h, 30)); flood_stop(h); stop(p)
    say("后台标签刷屏", flow); say("后台标签刷屏时，在前台打字到上屏毫秒", [k and summary(k) for k in keys])


def ten():
    h, p, w = terminal("ten")
    for _ in range(9): open_tab(h); time.sleep(.7)
    time.sleep(5); say("10 个终端内存 MB", mem(p.pid)); say("10 个终端空闲 CPU%", busy(p.pid, 15)); fb.png("desktop-ten-tabs"); stop(p)


xv = None
try:
    if A.shots: os.makedirs(A.shots, exist_ok=True)
    say("测的是", {"程序": A.name or os.path.basename(A.bin), "程序字节": os.path.getsize(A.bin), "时间": time.strftime("%Y-%m-%d %H:%M UTC", time.gmtime())})
    say("机器", {"CPU": re.search(r"model name\s*: (.*)", open("/proc/cpuinfo").read())[1], "核": os.cpu_count(), "内存 MB": int(open("/proc/meminfo").read().split()[1]) // 1024, "系统": os.uname().release, "开测前负载": os.getloadavg()[0], "屏幕": f"{W}x{H} 软件显卡"})
    random.seed(1); words = "lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor".split(); os.makedirs(TMP + "/fb")
    with open(TMP + "/flood.dat", "w") as f:
        for _ in range(40000): f.write("".join(f"\x1b[38;5;{random.randrange(256)}m{random.choice(words)}\x1b[0m " for _ in range(9)) + "\n")
    xe = {**os.environ}; xe.update({"LD_LIBRARY_PATH": A.lib} if A.lib else {})
    xv = subprocess.Popen([A.xvfb, f":{A.display}", "-screen", "0", f"{W}x{H}x24", "-nolisten", "tcp", "-fbdir", TMP + "/fb"], env=xe, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(100):
        if os.path.exists(f"/tmp/.X11-unix/X{A.display}"): break
        time.sleep(.1)
    else: sys.exit("Xvfb 没起来")
    time.sleep(.6); fb = FB(TMP + "/fb/Xvfb_screen0"); x = X(A.display)
    for step in (startup, timeline, one_terminal, flood_front, flood_new_tab, flood_back, ten):
        if not A.only or step.__name__ in A.only.split(","): step()
finally:
    for p in list(LIVE): stop(p)
    if xv: xv.terminate(); xv.wait()
    with open(A.out, "w") as f: json.dump(R, f, ensure_ascii=False, indent=1); f.write("\n")
    shutil.rmtree(TMP, ignore_errors=True)
