#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline self-test for scripts/vpn-e2e/lib/install-ca.py (stdlib only, no device).

Run directly:

    python3 scripts/vpn-e2e/lib/test_install_ca.py
(or via the helper name `test_install_ca.py`)

It covers the pure pieces of the locale-robust UI flow:
  * `cmd locale set-app-locales` command building and `get-app-locales` parsing;
  * LocaleController forcing Settings/DocumentsUI to en-US and restoring the saved
    locale (or `--default`) through a fake adb;
  * the English text anchors and the locale-independent resource-id/content-desc
    fallbacks (warning positive button, Trusted credentials User tab, dialog button);
  * the Trusted credentials open wait falling back to the locale-independent
    activity class name (`TrustedCredentialsSettings`);
  * the honestly scoped localization claim: the three Settings menu rows fall back to a
    best-effort resource-id token (English text still first, no wrong row selected), the
    certificate filename is locale-independent, and the DocumentsUI picker-open labels are
    English-only (a localized picker without the filename is not recognized).
"""

import importlib.util
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
MODULE_PATH = os.path.join(HERE, "install-ca.py")


def _load():
    spec = importlib.util.spec_from_file_location("vpn_e2e_install_ca", MODULE_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


ca = _load()


def make_screen(xml):
    # Ui._parse only touches ET and the parsed nodes; adb is unused for parsing.
    ui = ca.Ui(None)
    return ui._parse(xml)


def test_locale_command_builders():
    assert ca.build_set_app_locales_cmd("com.android.settings", "en-US") == (
        "cmd locale set-app-locales com.android.settings --user 0 en-US"
    )
    assert ca.build_set_app_locales_cmd("com.android.settings", restore_default=True) == (
        "cmd locale set-app-locales com.android.settings --user 0 --default"
    )
    assert ca.build_set_app_locales_cmd("pkg", "fr-FR") == (
        "cmd locale set-app-locales pkg --user 0 fr-FR"
    )
    assert ca.build_get_app_locales_cmd("pkg") == (
        "cmd locale get-app-locales pkg --user 0"
    )
    assert ca.parse_get_app_locales_output("") == ""
    assert ca.parse_get_app_locales_output("Default\n") == ""
    assert ca.parse_get_app_locales_output("fr-FR\n") == "fr-FR"
    assert ca.parse_get_app_locales_output("[de-DE]\n") == "de-DE"


class FakeAdb:
    def __init__(self, locales):
        self.locales = dict(locales)
        self.commands = []

    def shell(self, cmd, timeout=60, check=False):
        self.commands.append(cmd)
        if cmd.startswith("cmd locale get-app-locales "):
            package = cmd.split()[3]
            return 0, self.locales.get(package, "")
        if cmd.startswith("cmd locale set-app-locales "):
            parts = cmd.split()
            package = parts[3]
            if "--default" in parts:
                self.locales.pop(package, None)
            else:
                self.locales[package] = parts[-1]
            return 0, ""
        return 0, ""


def test_locale_controller_apply_and_restore():
    fake = FakeAdb({"com.android.settings": "fr-FR", "com.google.android.documentsui": ""})
    lc = ca.LocaleController(fake)
    lc.apply_english()
    assert fake.locales["com.android.settings"] == "en-US"
    assert fake.locales["com.google.android.documentsui"] == "en-US"
    assert lc.applied is True
    lc.restore()
    assert fake.locales["com.android.settings"] == "fr-FR"
    assert "com.google.android.documentsui" not in fake.locales
    assert any("--default" in c for c in fake.commands)


class FailingAdb:
    def shell(self, cmd, timeout=60, check=False):
        return 1, "permission denied"


def test_locale_controller_tolerates_failure():
    lc = ca.LocaleController(FailingAdb())
    lc.apply_english()  # must not raise
    assert lc.applied is False
    lc.restore()  # must not raise


def test_warning_positive_fallback_by_resource_id():
    xml = (
        '<hierarchy rotation="0">'
        '<node text="" resource-id="" class="android.widget.FrameLayout" '
        'content-desc="" clickable="false" bounds="[0,0][1080,2400]">'
        '<node text="ATTENTION" resource-id="android:id/alertTitle" class="android.widget.TextView" '
        'content-desc="" clickable="false" bounds="[20,100][1000,200]" />'
        '<node text="INSTALLER" resource-id="android:id/button1" class="android.widget.Button" '
        'content-desc="" clickable="true" bounds="[500,2100][1000,2300]" />'
        '<node text="ANNULER" resource-id="android:id/button2" class="android.widget.Button" '
        'content-desc="" clickable="true" bounds="[50,2100][450,2300]" />'
        '</node></hierarchy>'
    )
    screen = make_screen(xml)
    node = ca.find_warning_positive(screen)
    assert node is not None and node.get("resource-id") == "android:id/button1", (
        "non-English warning must fall back to the AlertDialog positive button"
    )
    assert ca.find_dialog_button(screen).get("resource-id") == "android:id/button1"

    english = xml.replace("INSTALLER", "INSTALL ANYWAY")
    node = ca.find_warning_positive(make_screen(english))
    assert node is not None and ca.norm(node.get("text")) == "install anyway"


def test_user_tab_fallback_by_resource_id():
    localized = (
        '<hierarchy rotation="0">'
        '<node text="" resource-id="" class="android.widget.FrameLayout" '
        'content-desc="" clickable="false" bounds="[0,0][1080,2400]">'
        '<node text="Utilisateur" resource-id="com.android.settings:id/tab_user" '
        'class="android.widget.TextView" content-desc="Utilisateur" clickable="true" '
        'selected="true" bounds="[0,100][540,200]" />'
        '<node text="Système" resource-id="com.android.settings:id/tab_system" '
        'class="android.widget.TextView" content-desc="Système" clickable="true" '
        'selected="false" bounds="[540,100][1080,200]" />'
        '</node></hierarchy>'
    )
    screen = make_screen(localized)
    tab = ca.find_user_tab(screen)
    assert tab is not None and "tab_user" in (tab.get("resource-id") or ""), (
        "translated User tab must be found via its resource-id"
    )

    english = localized.replace('content-desc="Utilisateur"', 'content-desc="User"').replace(
        'com.android.settings:id/tab_user', 'com.android.settings:id/tab_one'
    )
    tab = ca.find_user_tab(make_screen(english))
    assert tab is not None and tab.get("content-desc") == "User"


def _row_xml(text, rid, y):
    return (
        f'<node text="{text}" resource-id="{rid}" '
        'class="android.widget.LinearLayout" content-desc="" clickable="true" '
        f'bounds="[40,{y}][1040,{y + 100}]" />'
    )


def _screen_with_rows(rows):
    xml = (
        '<hierarchy rotation="0">'
        '<node text="" resource-id="" class="android.widget.FrameLayout" '
        'content-desc="" clickable="false" bounds="[0,0][1080,2400]">'
        + "".join(rows)
        + '</node></hierarchy>'
    )
    return make_screen(xml)


def test_menu_row_anchor_fallbacks():
    # Non-English labels with AOSP-like resource-id tokens: the row finder falls back to the id
    # (no text anchor matches).
    localized = _screen_with_rows([
        _row_xml("Chiffrement et identifiants", "com.android.settings:id/encryption_and_credentials", 300),
        _row_xml("Installer un certificat", "com.android.settings:id/install_a_certificate", 500),
        _row_xml("Certificat CA", "com.android.settings:id/ca_certificate", 700),
    ])
    assert ca.norm(ca.find_encryption_credentials(localized).get("resource-id")).endswith(
        "encryption_and_credentials"
    )
    assert ca.norm(ca.find_install_a_certificate(localized).get("resource-id")).endswith(
        "install_a_certificate"
    )
    assert ca.norm(ca.find_ca_certificate(localized).get("resource-id")).endswith(
        "ca_certificate"
    )

    # English text anchors still win (returns the text node, not a foreign id match).
    english = _screen_with_rows([
        _row_xml("Encryption &amp; credentials", "com.android.settings:id/pref_row", 300),
        _row_xml("Install a certificate", "com.android.settings:id/pref_row2", 500),
        _row_xml("CA certificate", "com.android.settings:id/pref_row3", 700),
    ])
    assert ca.norm(ca.find_encryption_credentials(english).get("text")) == (
        "encryption & credentials"
    )
    assert ca.norm(ca.find_install_a_certificate(english).get("text")) == "install a certificate"
    assert ca.norm(ca.find_ca_certificate(english).get("text")) == "ca certificate"

    # Missing rows return None (no arbitrary node chosen).
    only_encryption = _screen_with_rows([
        _row_xml("Chiffrement", "com.android.settings:id/encryption_and_credentials", 300),
    ])
    assert ca.find_install_a_certificate(only_encryption) is None
    assert ca.find_ca_certificate(only_encryption) is None
    assert ca.find_encryption_credentials(_screen_with_rows([])) is None


def test_picked_file_and_picker_open_localization_scope():
    localized_with_file = _screen_with_rows([
        _row_xml("Récents", "com.google.android.documentsui:id/title", 100),
        _row_xml("vpn-e2e-ca.crt", "com.google.android.documentsui:id/title", 300),
    ])
    file_node = ca.find_picked_file(localized_with_file)
    assert file_node is not None and file_node.get("text") == "vpn-e2e-ca.crt"
    assert ca.documentsui_picker_open(localized_with_file) is file_node

    # Documented limitation: the picker-open labels are English-only; a localized picker that
    # does not show the certificate filename yet is not recognized (forced en-US covers it).
    localized_no_file = _screen_with_rows([
        _row_xml("Récents", "com.google.android.documentsui:id/title", 100),
    ])
    assert ca.find_picked_file(localized_no_file) is None
    assert ca.documentsui_picker_open(localized_no_file) is None

    english = _screen_with_rows([
        _row_xml("Recent files", "com.google.android.documentsui:id/title", 100),
    ])
    assert ca.norm(ca.documentsui_picker_open(english).get("text")) == "recent files"
    show_roots = make_screen(
        '<hierarchy rotation="0">'
        '<node text="" resource-id="" class="android.widget.FrameLayout" '
        'content-desc="" clickable="false" bounds="[0,0][1080,2400]">'
        '<node text="" resource-id="com.google.android.documentsui:id/drawer" '
        'class="android.widget.ImageButton" content-desc="Show roots" clickable="true" '
        'bounds="[0,60][120,180]" /></node></hierarchy>'
    )
    assert ca.documentsui_picker_open(show_roots) is not None


class FakeUiEmpty:
    def dump(self):
        return make_screen(
            '<hierarchy rotation="0"><node text="" resource-id="" '
            'class="android.widget.FrameLayout" content-desc="" clickable="false" '
            'bounds="[0,0][1080,2400]"></node></hierarchy>'
        )


def test_open_trusted_credentials_focus_fallback():
    class FocusAdb:
        def __init__(self):
            self.shells = []

        def shell(self, cmd, timeout=60, check=False):
            self.shells.append(cmd)
            return 0, ""

        def current_focus(self):
            return "mCurrentFocus=Window{abc u0 com.android.settings/com.android.settings.security.TrustedCredentialsSettings}"

    class Drv:
        adb = FocusAdb()
        ui = FakeUiEmpty()

    screen = ca._open_trusted_credentials(Drv())
    assert screen is not None
    assert any("TRUSTED_CREDENTIALS" in c for c in Drv.adb.shells)


TESTS = [
    test_locale_command_builders,
    test_locale_controller_apply_and_restore,
    test_locale_controller_tolerates_failure,
    test_warning_positive_fallback_by_resource_id,
    test_user_tab_fallback_by_resource_id,
    test_menu_row_anchor_fallbacks,
    test_picked_file_and_picker_open_localization_scope,
    test_open_trusted_credentials_focus_fallback,
]


def main():
    failures = []
    for test in TESTS:
        try:
            test()
        except AssertionError as exc:
            failures.append((test.__name__, str(exc)))
            print("FAIL %s: %s" % (test.__name__, exc))
        except Exception as exc:  # noqa: BLE001
            failures.append((test.__name__, "%s: %s" % (exc.__class__.__name__, exc)))
            print("ERROR %s: %s: %s" % (test.__name__, exc.__class__.__name__, exc))
        else:
            print("PASS %s" % test.__name__)
    print(
        "install-ca self-test: %d passed, %d failed (of %d)"
        % (len(TESTS) - len(failures), len(failures), len(TESTS))
    )
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
