#!/usr/bin/env python3
"""Install a lab CA certificate as a user CA on a booted Android device/emulator.

Usage: install-ca.py <serial> <ca-cert-path>

On API 37 (Android 17) non-root Play Store images, `adb shell am start` with
CertInstaller is redirected to Settings, and the CertInstaller activity that
actually imports the CA is not exported, so the CA must be installed through
the Settings UI:

    Settings: More security & privacy
      -> Encryption & credentials
      -> Install a certificate
      -> CA certificate
      -> (warning) INSTALL ANYWAY
      -> DocumentsUI picker: <file>
      -> (CertInstaller imports the certificate and returns to Settings)

Verification opens Settings -> Trusted credentials -> User tab, opens the
installed entry and compares its SHA-256 fingerprint (shown by Settings in
android:id/sha256_fingerprint) with the SHA-256 of the DER certificate on the
host. Success is only reported when the fingerprints match.

If the fingerprint is already trusted before installing, the script exits 0
without touching the UI flow again (idempotent rerun).

Only standard-library Python 3 and `adb` are required.
"""

import base64
import hashlib
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REMOTE_DIR = "/sdcard/Download"
REMOTE_NAME = "vpn-e2e-ca.crt"
REMOTE_PATH = f"{REMOTE_DIR}/{REMOTE_NAME}"
DEVICE_UI_XML = "/sdcard/vpn-e2e-ui.xml"

LOG_DIR = os.environ.get("VPN_E2E_LOG_DIR") or "/tmp/vpn-e2e-ca-logs"

SEC = "com.android.settings:id/trusted_credential_subject_primary"
SETTINGS_PKG = "com.android.settings"


def log(msg):
    print(f"[install-ca] {msg}", flush=True)


class InstallError(RuntimeError):
    pass


# --------------------------------------------------------------------------
# adb
# --------------------------------------------------------------------------

def find_adb():
    candidates = []
    for env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env)
        if val:
            candidates.append(os.path.join(val, "platform-tools", "adb"))
    home = os.path.expanduser("~")
    candidates += [
        os.path.join(home, "Android", "Sdk", "platform-tools", "adb"),
        os.path.join(home, "Android", "SDK", "platform-tools", "adb"),
    ]
    found = shutil.which("adb")
    if found:
        candidates.append(found)
    for c in candidates:
        if os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    raise InstallError(
        "adb not found (looked in ANDROID_HOME, ANDROID_SDK_ROOT, "
        "~/Android/Sdk/platform-tools, ~/Android/SDK/platform-tools, PATH)"
    )


class Adb:
    def __init__(self, binary, serial):
        self.binary = binary
        self.serial = serial

    def run(self, *args, timeout=60, check=False, binary=False):
        cmd = [self.binary, "-s", self.serial] + list(args)
        try:
            p = subprocess.run(
                cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=timeout,
                text=not binary,
                errors=None if binary else "replace",
            )
        except subprocess.TimeoutExpired as e:
            raise InstallError(
                f"adb command timed out after {timeout}s: {' '.join(cmd[1:])}"
            ) from e
        if check and p.returncode != 0:
            out = p.stdout.decode("utf-8", "replace") if binary else p.stdout
            raise InstallError(
                f"adb command failed ({p.returncode}): {' '.join(cmd[1:])}\n{out}"
            )
        return p.returncode, p.stdout

    def shell(self, cmd, timeout=60, check=False):
        return self.run("shell", cmd, timeout=timeout, check=check)

    def shell_str(self, cmd, timeout=60, check=False):
        _, out = self.shell(cmd, timeout=timeout, check=check)
        return out.replace("\r\n", "\n").replace("\r", "\n")

    def devices(self):
        rc, out = self.run("devices", timeout=20)
        return out

    def current_focus(self):
        out = self.shell_str("dumpsys window | grep -E 'mCurrentFocus' | head -1", timeout=30)
        return out.strip()


# --------------------------------------------------------------------------
# Certificate parsing (pure Python, no openssl dependency)
# --------------------------------------------------------------------------

def read_certificate(path):
    try:
        with open(path, "r", encoding="ascii", errors="strict") as f:
            text = f.read()
    except OSError as e:
        raise InstallError(f"cannot read certificate {path}: {e}")
    blocks = re.findall(
        r"-----BEGIN CERTIFICATE-----\s*(.*?)\s*-----END CERTIFICATE-----",
        text,
        re.S,
    )
    if not blocks:
        raise InstallError(f"{path} does not contain a PEM CERTIFICATE block")
    der = base64.b64decode("".join(blocks[0].split()))
    if len(der) < 100:
        raise InstallError(f"{path}: PEM certificate body is too short")
    sha256 = hashlib.sha256(der).hexdigest().upper()
    fp = ":".join(sha256[i : i + 2] for i in range(0, len(sha256), 2))
    names = parse_subject_names(der)
    return der, fp, names


def _der_tlv(buf, off):
    """Read one DER TLV at off; return (tag, header_len, value_len, value_off)."""
    if off >= len(buf):
        raise ValueError("truncated DER")
    tag = buf[off]
    off += 1
    if tag & 0x1F == 0x1F:  # high tag number form
        while off < len(buf) and buf[off] & 0x80:
            off += 1
        off += 1
    length = buf[off]
    off += 1
    if length & 0x80:
        n = length & 0x7F
        if n == 0 or n > 4 or off + n > len(buf):
            raise ValueError("bad DER length")
        length = int.from_bytes(buf[off : off + n], "big")
        off += n
    if off + length > len(buf):
        raise ValueError("DER length beyond buffer")
    return tag, length, off


def _der_children(buf, start, end):
    out = []
    off = start
    while off < end:
        tag = buf[off]
        _, length, voff = _der_tlv(buf, off)
        out.append((tag, voff, length))
        off = voff + length
    return out


_OID_NAMES = {
    bytes.fromhex("550403"): "CN",
    bytes.fromhex("55040a"): "O",
    bytes.fromhex("55040b"): "OU",
}


def _decode_der_string(tag, raw):
    try:
        if tag == 0x1E:  # BMPString
            return raw.decode("utf-16-be", "replace")
        if tag == 0x1C:  # UniversalString
            return raw.decode("utf-32-be", "replace")
        return raw.decode("utf-8", "replace")
    except Exception:
        return raw.decode("latin-1", "replace")


def parse_subject_names(der):
    """Return an ordered list of (attr_short_name, value) from the subject DN."""
    try:
        # Certificate ::= SEQUENCE { tbsCertificate SEQUENCE, ... }
        _, _, cert_voff = _der_tlv(der, 0)
        # tbsCertificate children
        tbs_tag, tbs_len, tbs_voff = _der_tlv(der, cert_voff)
        children = _der_children(der, tbs_voff, tbs_voff + tbs_len)
        idx = 0
        # optional [0] version
        if children and children[0][0] == 0xA0:
            idx = 1
        # serialNumber, signature, issuer, validity, subject
        if len(children) < idx + 5:
            return []
        subj_tag, subj_off, subj_len = children[idx + 4]
        if subj_tag != 0x30:
            return []
        names = []
        for rdn_tag, rdn_off, rdn_len in _der_children(der, subj_off, subj_off + subj_len):
            if rdn_tag != 0x31:
                continue
            for atv_tag, atv_off, atv_len in _der_children(der, rdn_off, rdn_off + rdn_len):
                if atv_tag != 0x30:
                    continue
                atv = _der_children(der, atv_off, atv_off + atv_len)
                if len(atv) < 2 or atv[0][0] != 0x06:
                    continue
                oid = bytes(der[atv[0][1] : atv[0][1] + atv[0][2]])
                short = _OID_NAMES.get(oid)
                if not short:
                    continue
                vtag, voff, vlen = atv[1]
                names.append((short, _decode_der_string(vtag, bytes(der[voff : voff + vlen]))))
        return names
    except Exception:
        return []


def display_names(names):
    """Names Settings is likely to show as the certificate's primary/secondary."""
    out = []
    for want in ("CN", "O", "OU"):
        for k, v in names:
            if k == want and v and v not in out:
                out.append(v)
    return out


# --------------------------------------------------------------------------
# UI automation helpers
# --------------------------------------------------------------------------

def norm(text):
    if not text:
        return ""
    text = text.replace("\u2019", "'").replace("\u2018", "'").replace("\u00a0", " ")
    return re.sub(r"\s+", " ", text).strip().lower()


def first(*values):
    for v in values:
        if v is not None:
            return v
    return None


_BOUNDS_RE = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")


class Ui:
    def __init__(self, adb):
        self.adb = adb
        self.log_dir = LOG_DIR
        self._step = "init"

    def step(self, name):
        self._step = name

    # -- dumping ---------------------------------------------------------

    def dump(self, retries=4, delay=0.35):
        last = ""
        for _ in range(retries):
            self.adb.shell(
                f"uiautomator dump {DEVICE_UI_XML} >/dev/null 2>&1", timeout=30
            )
            _, xml = self.adb.shell(f"cat {DEVICE_UI_XML}", timeout=30)
            if xml and "<hierarchy" in xml:
                start = xml.find("<")
                try:
                    return self._parse(xml[start:])
                except ET.ParseError as e:
                    last = f"{e}: {xml[:200]!r}"
            else:
                last = f"empty dump: {xml[:200]!r}"
            time.sleep(delay)
        raise InstallError(f"uiautomator dump failed (step {self._step}): {last}")

    def _parse(self, xml_text):
        root = ET.fromstring(xml_text)
        nodes = []
        parents = {}

        def walk(el, parent):
            for ch in list(el):
                if ch.tag == "node":
                    parents[ch] = parent
                    nodes.append(ch)
                    walk(ch, ch)

        walk(root, None)
        return Screen(nodes, parents)

    # -- debug artifacts -------------------------------------------------

    def save_debug(self, label):
        try:
            os.makedirs(self.log_dir, exist_ok=True)
            stamp = time.strftime("%Y%m%d-%H%M%S")
            base = os.path.join(self.log_dir, f"{stamp}-{label}")
            try:
                _, xml = self.adb.shell(f"cat {DEVICE_UI_XML}", timeout=30)
                with open(base + "-window.xml", "w", encoding="utf-8") as f:
                    f.write(xml or "")
            except Exception:
                pass
            try:
                _, png = self.adb.run("exec-out", "screencap -p", binary=True, timeout=30)
                with open(base + "-screen.png", "wb") as f:
                    f.write(png)
            except Exception:
                pass
            log(f"saved debug UI dump/screenshot: {base}-*")
        except Exception as e:  # never mask the original failure
            log(f"could not save debug artifacts: {e}")


class Screen:
    def __init__(self, nodes, parents):
        self.nodes = nodes
        self.parents = parents
        self.x1, self.y1, self.x2, self.y2 = 0, 0, 1080, 2400
        for n in nodes:
            b = parse_bounds(n.get("bounds"))
            if b and b[2] - b[0] >= 300 and b[3] - b[1] >= 300:
                self.x1, self.y1, self.x2, self.y2 = b
                break

    @property
    def width(self):
        return self.x2 - self.x1

    @property
    def height(self):
        return self.y2 - self.y1

    def _visible(self, node):
        b = parse_bounds(node.get("bounds"))
        if not b:
            return False
        x1, y1, x2, y2 = b
        if x2 - x1 <= 1 or y2 - y1 <= 1:
            return False
        # at least partially inside the screen and not collapsed at an edge
        if y2 <= self.y1 + 60 or y1 >= self.y2 - 60:
            return False
        if x2 <= self.x1 or x1 >= self.x2:
            return False
        return True

    def find_text(self, text, exact=True):
        want = norm(text)
        for n in self.nodes:
            if not self._visible(n):
                continue
            t = norm(n.get("text"))
            if not t:
                continue
            if (t == want) if exact else (want in t):
                return n
        return None

    def find_text_any(self, texts, exact=True):
        for t in texts:
            n = self.find_text(t, exact=exact)
            if n is not None:
                return n
        return None

    def find_attr(self, **attrs):
        for n in self.nodes:
            if not self._visible(n):
                continue
            ok = True
            for k, v in attrs.items():
                key = k.replace("_", "-")
                if n.get(key) != v:
                    ok = False
                    break
            if ok:
                return n
        return None

    def find_desc_contains(self, needle, clickable_only=False):
        needle = norm(needle)
        for n in self.nodes:
            if not self._visible(n):
                continue
            if clickable_only and n.get("clickable") != "true":
                continue
            if needle in norm(n.get("content-desc")):
                return n
        return None

    def find_res(self, res_id):
        for n in self.nodes:
            if self._visible(n) and n.get("resource-id") == res_id:
                return n
        return None

    def texts(self):
        return [n.get("text") for n in self.nodes if n.get("text")]

    # -- interaction -----------------------------------------------------

    def clickable_target(self, node):
        cur = node
        if cur.get("clickable") == "true":
            return cur
        p = self.parents.get(node)
        while p is not None:
            if p.get("clickable") == "true":
                return p
            p = self.parents.get(p)
        return node

    def center_of(self, node):
        b = parse_bounds(node.get("bounds"))
        if not b:
            raise InstallError(f"node has no bounds: {node.get('text')!r}")
        return ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)

    def tap_node(self, adb, node):
        target = self.clickable_target(node)
        x, y = self.center_of(target)
        log(f"tap ({x},{y}) on {node.get('text')!r}/{node.get('content-desc')!r} "
            f"res={node.get('resource-id')!r}")
        adb.shell(f"input tap {x} {y}", timeout=20)

    def swipe_up(self, adb):
        x = self.x1 + self.width // 2
        y_from = self.y1 + int(self.height * 0.78)
        y_to = self.y1 + int(self.height * 0.28)
        adb.shell(f"input swipe {x} {y_from} {x} {y_to} 300", timeout=20)


def parse_bounds(b):
    if not b:
        return None
    m = _BOUNDS_RE.fullmatch(b.strip())
    if not m:
        return None
    return tuple(int(g) for g in m.groups())


class Driver:
    def __init__(self, adb, ui):
        self.adb = adb
        self.ui = ui

    def wait(self, predicate, timeout, what):
        deadline = time.time() + timeout
        last_err = None
        while time.time() < deadline:
            try:
                screen = self.ui.dump()
                result = predicate(screen)
                if result is not None and result is not False:
                    return screen, result
            except InstallError as e:
                last_err = e
            time.sleep(0.4)
        detail = f": {last_err}" if last_err else ""
        raise InstallError(f"timed out after {timeout}s waiting for {what}{detail}")

    def wait_focus_not(self, substrings, timeout, what):
        deadline = time.time() + timeout
        focus = ""
        while time.time() < deadline:
            focus = self.adb.current_focus()
            if focus and not any(s in focus.lower() for s in substrings):
                return focus
            time.sleep(0.4)
        raise InstallError(f"timed out after {timeout}s waiting for {what} (focus={focus!r})")

    def scroll_to_text(self, text, max_swipes=8):
        for i in range(max_swipes + 1):
            screen = self.ui.dump()
            node = screen.find_text(text)
            if node is not None:
                return screen, node
            if i == max_swipes:
                break
            log(f"scroll: {text!r} not visible, swiping up ({i + 1}/{max_swipes})")
            screen.swipe_up(self.adb)
            time.sleep(0.7)
        raise InstallError(
            f"could not find {text!r} after {max_swipes} swipes; visible: {screen.texts()[:30]}"
        )


# --------------------------------------------------------------------------
# Trusted credentials verification
# --------------------------------------------------------------------------

def _open_trusted_credentials(drv):
    adb = drv.adb
    adb.shell("am start -W -a com.android.settings.TRUSTED_CREDENTIALS", timeout=60)
    _, node = drv.wait(
        lambda s: first(
            s.find_attr(content_desc="User"), s.find_text("Trusted credentials")
        ),
        15,
        "Trusted credentials screen",
    )
    return node


def _select_user_tab(drv):
    for _ in range(3):
        screen = drv.ui.dump()
        tab = screen.find_attr(content_desc="User")
        if tab is not None and tab.get("selected") == "true":
            return screen
        if tab is None:
            tab = screen.find_text("User")
        if tab is None:
            raise InstallError(f"'User' tab not found; texts={screen.texts()[:20]}")
        screen.tap_node(drv.adb, tab)
        try:
            screen, _ = drv.wait(
                lambda s: s.find_attr(content_desc="User", selected="true"),
                5,
                "Trusted credentials User tab",
            )
            return screen
        except InstallError:
            continue
    raise InstallError("could not select Trusted credentials 'User' tab")


def _user_entries(screen):
    out = []
    for n in screen.nodes:
        if n.get("resource-id") == SEC and screen._visible(n):
            out.append(n)
    return out


def _close_cert_dialog(drv):
    for _ in range(3):
        screen = drv.ui.dump()
        for res in ("android:id/button1", "android:id/button2"):
            n = screen.find_res(res)
            if n is not None and norm(n.get("text")) in ("ok", "cancel", "close"):
                screen.tap_node(drv.adb, n)
                time.sleep(0.4)
                return
        drv.adb.shell("input keyevent KEYCODE_BACK", timeout=20)
        time.sleep(0.4)


def verify_installed(drv, expected_fp, expected_names):
    """Return (True, display_name) if the exact certificate is in User CAs."""
    _open_trusted_credentials(drv)
    screen = _select_user_tab(drv)
    time.sleep(0.5)
    screen = drv.ui.dump()
    entries = _user_entries(screen)
    if not entries:
        log("Trusted credentials -> User tab is empty")
        return False, None
    log(f"User tab has {len(entries)} entr{'y' if len(entries) == 1 else 'ies'}: "
        f"{[n.get('text') for n in entries]}")
    wanted = [norm(n) for n in expected_names]
    ordered = [n for n in entries if wanted and norm(n.get("text")) in wanted]
    if len(entries) <= 8:
        ordered += [n for n in entries if n not in ordered]
    seen_names = []
    for idx in range(len(ordered)):
        screen = drv.ui.dump()
        entries = _user_entries(screen)
        # re-find the idx-th candidate by its text from the current dump
        target_text = ordered[idx].get("text")
        candidates = [n for n in entries if n.get("text") == target_text]
        if not candidates:
            continue
        entry = candidates[0]
        name = entry.get("text")
        seen_names.append(name)
        screen.tap_node(drv.adb, entry)
        try:
            screen, fp_node = drv.wait(
                lambda s: s.find_res("android:id/sha256_fingerprint"),
                5,
                "certificate details dialog",
            )
        except InstallError:
            log(f"could not open details for {name!r}; skipping")
            _close_cert_dialog(drv)
            continue
        shown = fp_node.get("text") or ""
        shown_norm = re.sub(r"[^0-9A-Fa-f]", "", shown).upper()
        if shown_norm == expected_fp.replace(":", "").upper():
            log(f"certificate {name!r} matches SHA-256 {expected_fp}")
            _close_cert_dialog(drv)
            return True, name
        log(f"certificate {name!r} has SHA-256 {shown}, not a match")
        _close_cert_dialog(drv)
    log(f"certificate not found among User CAs (checked {seen_names})")
    return False, None


# --------------------------------------------------------------------------
# Settings UI install flow
# --------------------------------------------------------------------------

def _tap_when(drv, finder, tap_fn, timeout, what):
    screen, node = drv.wait(lambda s: finder(s), timeout, what)
    tap_fn(screen, node)
    return screen, node


def _install_flow(adb, drv):
    ui = drv.ui
    ui.step("open-settings")
    adb.shell(f"am force-stop {SETTINGS_PKG}")
    adb.shell("am force-stop com.google.android.documentsui")
    adb.shell("am force-stop com.android.certinstaller")
    time.sleep(0.3)
    adb.shell("am start -W -a com.android.settings.MORE_SECURITY_PRIVACY_SETTINGS", timeout=60)

    # 1. More security & privacy -> Encryption & credentials
    ui.step("find-encryption-credentials")
    drv.wait(
        lambda s: first(
            s.find_text("Encryption & credentials"),
            s.find_attr(content_desc="More security & privacy"),
            s.find_text("More security & privacy"),
        ),
        15,
        "More security & privacy screen",
    )
    screen, node = drv.scroll_to_text("Encryption & credentials", max_swipes=8)
    screen.tap_node(adb, node)

    # 2. Encryption & credentials -> Install a certificate
    ui.step("find-install-a-certificate")
    drv.wait(
        lambda s: first(
            s.find_text("Install a certificate"), s.find_text("Trusted credentials")
        ),
        10,
        "Encryption & credentials screen",
    )
    screen, node = drv.scroll_to_text("Install a certificate", max_swipes=4)
    screen.tap_node(adb, node)

    # 3. Install a certificate -> CA certificate
    ui.step("find-ca-certificate")
    drv.wait(
        lambda s: first(
            s.find_text("CA certificate"), s.find_text("Install a certificate")
        ),
        10,
        "Install a certificate screen",
    )
    screen, node = drv.scroll_to_text("CA certificate", max_swipes=3)
    screen.tap_node(adb, node)

    # 4. Warning -> INSTALL ANYWAY
    ui.step("warning-install-anyway")
    def find_install_anyway(s):
        for n in s.nodes:
            if s._visible(n) and "install anyway" in norm(n.get("text")):
                return n
        return None

    screen, node = drv.wait(find_install_anyway, 10, "CA certificate warning")
    log("CA certificate warning shown; tapping INSTALL ANYWAY")
    screen.tap_node(adb, node)

    # 5. DocumentsUI picker -> our .crt file
    ui.step("documentsui-pick-file")
    def find_file(s):
        for n in s.nodes:
            if s._visible(n) and norm(n.get("text")) == norm(REMOTE_NAME):
                return n
        return None

    picker_open = lambda s: first(
        s.find_text("Recent files"),
        s.find_text("Recent"),
        s.find_attr(content_desc="Show roots"),
        find_file(s),
    )
    drv.wait(picker_open, 12, "DocumentsUI certificate picker")
    try:
        screen, file_node = drv.wait(find_file, 8, f"{REMOTE_NAME} in picker")
    except InstallError:
        # Fallback: open the roots drawer and go to Downloads.
        log("file not in Recent; opening roots drawer -> Downloads")
        screen = ui.dump()
        roots = screen.find_attr(content_desc="Show roots")
        if roots is None:
            raise InstallError(
                f"neither {REMOTE_NAME} nor the roots drawer is visible: {screen.texts()[:20]}"
            )
        screen.tap_node(adb, roots)
        time.sleep(0.8)
        screen, dl = drv.wait(
            lambda s: s.find_text("Downloads"), 8, "Downloads root in drawer"
        )
        screen.tap_node(adb, dl)
        time.sleep(1.0)
        screen, file_node = drv.wait(find_file, 10, f"{REMOTE_NAME} in Downloads")
    screen.tap_node(adb, file_node)

    # 6. CertInstaller imports and returns to Settings
    ui.step("wait-cert-installed")
    drv.wait_focus_not(("documentsui", "certinstaller"), 15, "picker/import to finish")
    time.sleep(1.5)


# --------------------------------------------------------------------------
# Main
# --------------------------------------------------------------------------

def check_serial(adb, serial):
    out = adb.devices()
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0] == serial:
            if parts[1] != "device":
                raise InstallError(
                    f"device {serial} is in state {parts[1]!r} (need 'device'):\n{out}"
                )
            return
    raise InstallError(f"device {serial!r} not found in `adb devices`:\n{out}")


def ensure_screen_ready(adb):
    # best effort: wake and dismiss keyguard so Settings is usable
    adb.shell("input keyevent KEYCODE_WAKEUP")
    adb.shell("wm dismiss-keyguard")
    time.sleep(0.3)


def main(argv):
    if len(argv) != 3:
        print(f"usage: {argv[0]} <serial> <ca-cert-path>", file=sys.stderr)
        return 2
    serial, cert_path = argv[1], argv[2]
    log(f"serial={serial} cert={cert_path}")
    try:
        der, expected_fp, names = read_certificate(cert_path)
        log(f"certificate sha256={expected_fp} subject={names or '?'}")
        adb_bin = find_adb()
        adb = Adb(adb_bin, serial)
        check_serial(adb, serial)
        log(f"using adb: {adb_bin}")
        ensure_screen_ready(adb)
        ui = Ui(adb)
        drv = Driver(adb, ui)

        # Idempotence: if the exact certificate is already a trusted user CA,
        # do nothing and report success.
        try:
            already, shown_name = verify_installed(
                drv, expected_fp, display_names(names)
            )
            if already:
                log(f"certificate already installed as user CA ({shown_name!r}); "
                    "nothing to do")
                return 0
        except InstallError as e:
            log(f"pre-install trust check failed ({e}); continuing with install")

        log(f"pushing certificate to {REMOTE_PATH}")
        adb.run("push", cert_path, REMOTE_PATH, timeout=60, check=True)
        # best effort: ask the media provider to index the new file
        adb.shell(
            f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE "
            f"-d file://{REMOTE_PATH} >/dev/null 2>&1"
        )

        last_error = None
        for attempt in (1, 2):
            log(f"install attempt {attempt}/2 via Settings UI")
            try:
                _install_flow(adb, drv)
                ok, shown = verify_installed(drv, expected_fp, display_names(names))
                if ok:
                    log(f"verified: {shown!r} is trusted as a user CA "
                        f"(SHA-256 {expected_fp})")
                    return 0
                raise InstallError(
                    "after install, the certificate was not found in "
                    "Settings -> Trusted credentials -> User"
                )
            except InstallError as e:
                last_error = e
                log(f"attempt {attempt} failed: {e}")
                ui.save_debug(f"attempt{attempt}")
                if attempt == 1:
                    time.sleep(1.0)
        raise InstallError(f"certificate install failed: {last_error}")
    except InstallError as e:
        ui = locals().get("ui")
        if ui is not None:
            ui.save_debug("failure")
        log(f"FAILED: {e}")
        return 1
    except Exception as e:  # unexpected bug: still dump UI if possible and be clear
        ui = locals().get("ui")
        if ui is not None:
            ui.save_debug("error")
        log(f"UNEXPECTED ERROR: {type(e).__name__}: {e}")
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
