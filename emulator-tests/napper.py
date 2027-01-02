"""Checks in an emulator that the Napper patch unlocks premium.

Napper is a React Native baby-sleep tracker whose premium state lives in its Hermes
bytecode bundle. A free account ends onboarding with the "Napper Unlimited" paywall and
lands on a home screen carrying an "Unlock baby's dream schedule" upgrade card; a premium
account never sees the upsell. The test asserts the home screen carries no upgrade card
and that the Trends screen shows its real charts instead of the "Upgrade today to view
Trends" overlay.

An account can come from either of two paths:

* `--seed-data ACCOUNT.tgz` seeds a rooted phone's copied Napper data directory (MMKV
  stores included, unencrypted) into the fresh install, so the app launches straight to
  home signed in. Preferred — no network, no mail inbox.
* Without it, the test drives the whole onboarding headlessly — including creating the
  account through a Guerrilla Mail throwaway inbox and entering the magic-link code from
  the email.
"""

import argparse
import hashlib
import json
import re
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

from emulator import (
    adb, create_avd_if_missing, find_node, is_running, load_snapshot, save_snapshot, screen_nodes, shell,
    snapshot_names, start, stop, tap_node, wait_until,
)

PACKAGE = "com.napper"
PATCH_NAME = "Unlock Napper Premium"
PAYWALL_TITLE = "Sleep more with Napper Unlimited"
# "Calibrating" only shows during the onboarding flow's data crunch; a settled home
# screen carries "Swipe to switch" instead. Any of these means we're on home.
HOME_ANCHORS = ("Calibrating", "Swipe to switch", "Unlock baby's dream schedule")
UPGRADE_CARD = "Unlock baby's dream schedule"  # also a home anchor above
SHARE_MODAL = "Share your baby's profile"  # premium-only modal the patched app pops over home
TRENDS_ANCHOR = "Trends and statistics"
TRENDS_UPSELL = "Upgrade today to view Trends"
TRENDS_TRIAL = "Try for free"
TRENDS_TAB_TAP = "input tap 865 2169"  # rightmost tab on the 1080x2400 test device
CLOSE_PAYWALL_X = "input tap 991 201"  # the paywall's top-right close icon
SEED_REMOTE = "/data/local/tmp/napper-seed.tgz"
SNAPSHOT_VERSION = 2

GUERRILLA_API = "https://api.guerrillamail.com/ajax.php"


def nodes_of(*classes):
    return [node for node in screen_nodes() if (node.get("class") or "").endswith(classes)]


def labels_on_screen():
    return {text for text, description in node_labels() for text in (text, description) if text}


def node_labels():
    return [(node.get("text") or "", node.get("content-desc") or "") for node in screen_nodes()]


def log(message):
    print(message, flush=True)


def dismiss_share_modal():
    """Swipes away the premium "Share your baby's profile" modal when the patch reveals it."""
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if SHARE_MODAL in labels_on_screen():
            shell("input swipe 540 500 540 2200 300")
            time.sleep(2)
            return True
        time.sleep(1)
    return False


def tap_first(*labels, timeout_seconds=45, optional=False):
    """Taps the first of `labels` to appear; returns the tapped label, or None when optional."""
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        for label in labels:
            node = find_node(label)
            if node is not None:
                log(f"tap '{label}'")
                tap_node(node)
                time.sleep(3)
                return label
        time.sleep(2)
    if optional:
        log(f"optional {labels} never appeared")
        return None
    raise TimeoutError(f"None of {labels} appeared within {timeout_seconds}s")


def keyboard_is_open():
    return "mInputShown=true" in shell("dumpsys input_method")


def field_text():
    fields = nodes_of("EditText")
    return fields[0].get("text") if fields else None


def type_into_text_field(text):
    for attempt in range(3):
        # The screen may auto-focus the field with the keyboard already up; tapping then
        # would hit the keyboard, so only tap when no keyboard is showing.
        if not keyboard_is_open():
            field = nodes_of("EditText")
            if not field:
                raise TimeoutError("No text field on screen")
            tap_node(field[0])
            time.sleep(1)
        shell("input keyevent KEYCODE_MOVE_END")
        for _ in range(80):  # clear whatever the field kept from earlier attempts
            shell("input keyevent 67")
        shell(f"input text {text}")
        time.sleep(1)
        if (field_text() or "").strip() == text:  # the IME likes to append a trailing space
            if keyboard_is_open():
                shell("input keyevent 4")  # close the IME so buttons below it are tappable
                time.sleep(1)
            return
        log(f"text field still reads {field_text()!r}, retrying")
    raise TimeoutError(f"the text field never accepted {text!r}")


class GuerrillaInbox:
    """A throwaway inbox from the keyless Guerrilla Mail API."""

    def __init__(self):
        account = self._call("get_email_address")
        # check_email only accepts the sid that set_email_user hands back, not the one
        # from get_email_address.
        pinned = self._call("set_email_user", email_user=account["email_addr"].split("@")[0])
        self.address = pinned["email_addr"]
        self.sid = pinned["sid_token"]

    def _call(self, action, **parameters):
        query = urllib.parse.urlencode({"f": action, "sid": self.sid if hasattr(self, "sid") else "", **parameters})
        request = urllib.request.Request(f"{GUERRILLA_API}?{query}", headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)

    def magic_code(self, timeout_seconds=120):
        deadline = time.monotonic() + timeout_seconds
        while time.monotonic() < deadline:
            listing = self._call("check_email", seq=0)
            for message in listing.get("list", []):
                if "magic" in (message.get("mail_subject") or "").lower():
                    email = self._call("fetch_email", email_id=message["mail_id"])
                    body = (email.get("mail_body") or "") + (email.get("mail_excerpt") or "")
                    match = re.search(r"magic-link/(\d+)", body)
                    if match:
                        return match.group(1)
            time.sleep(5)
        raise TimeoutError("No magic-link email arrived")


def sign_in_with_email():
    tap_first("Continue with email")
    wait_for_node("Enter email...", "the email field", 30)
    inbox = GuerrillaInbox()
    type_into_text_field(inbox.address)
    # The Sign in tap occasionally lands on an element underneath and fires an
    # ACTION_SEND chooser instead; back out and retry while we're still in the sheet.
    for attempt in range(4):
        tap_first("Sign in")
        time.sleep(3)
        if "com.napper" in shell("dumpsys window | grep mCurrentFocus"):
            break
        log("a share sheet stole the Sign in tap, backing out")
        shell("input keyevent 4")
        time.sleep(2)
    wait_for_node("Enter one-time code", "the one-time code screen", 60)
    code = inbox.magic_code()
    type_into_text_field(code)
    time.sleep(10)


def wait_for_node(label, description, timeout_seconds=60):
    # wait_until needs a truthy result; a leaf uiautomator Element is falsy, so hand it the node itself.
    def found():
        node = find_node(label)
        return None if node is None else node

    return wait_until(found, description, timeout_seconds)


QUESTION_ANSWERS = [  # hints are matched case-insensitively
    ("how did you find us?", ("Google", "Next")),
    ("mentioned napper to you?", ("No", "Next")),
    ("has your baby arrived?", ("Yes, today",)),  # born today skips the due-date calendar
    ("your first-born?", ("Yes", "Next")),
    ("first-time parent?", ("Yes", "Next")),
    ("how old are you?", ("25-34", "Next")),
    ("who are you to", ("Mom", "Next")),  # the question interpolates the baby's name
    ("other family members?", ("No", "Next")),
]


def matched_answers(labels):
    for hint, answers in QUESTION_ANSWERS:
        if any(hint in label.lower() for label in labels):
            return answers
    return None


def answer_questions():
    """Answers the onboarding questionnaire until the sign-in screen, then the name sheet."""
    deadline = time.monotonic() + 420
    previous_labels = set()
    while time.monotonic() < deadline:
        labels = labels_on_screen()
        if not labels:  # a failed uiautomator dump usually means the screen dozed off
            shell("input keyevent KEYCODE_WAKEUP")
            shell("input swipe 540 1800 540 600 300")
            time.sleep(2)
            continue
        if any("Join 1+ million" in label for label in labels):
            return
        if any("how did you find us?" in label.lower() for label in labels):
            tap_first("Google", timeout_seconds=15)
            # The options are randomly reordered and can bury the floating Next button;
            # scroll them up so the button is clear.
            shell("input swipe 540 1800 540 700 300")
            time.sleep(1)
            tap_first("Next", timeout_seconds=15)
            continue
        answers = matched_answers(labels)
        if answers is not None:
            for answer in answers:  # e.g. pick an option, then the Next it reveals
                tap_first(answer, timeout_seconds=20)
        elif any("name?" in label.lower() for label in labels) and nodes_of("EditText"):
            # both the baby's and the parent's name screens; the born-today path asks
            # for the baby's name before sign-in.
            is_baby = any("baby" in label.lower() for label in labels)
            log("typing the baby's name" if is_baby else "typing the parent's name")
            type_into_text_field("Leo" if is_baby else "Emma")
            tap_first("Next", timeout_seconds=15)
        elif "Skip" in labels:
            tap_first("Skip", timeout_seconds=10)
        elif any(label in labels for label in ("Next", "Get started")):
            tap_first("Next", "Get started", timeout_seconds=15)
        elif labels != previous_labels:
            log(f"unmatched screen: {sorted(labels)[:6]}")
            previous_labels = labels
            time.sleep(3)
        else:
            log(f"stuck on: {sorted(labels)[:6]}")
            shell("input keyevent KEYCODE_WAKEUP")
            shell("input swipe 540 1800 540 600 300")  # nudge a screen with no known control
            time.sleep(3)
    raise TimeoutError("the questionnaire never reached the sign-in screen")


def complete_onboarding():
    answer_questions()
    tap_first("ALLOW", timeout_seconds=30, optional=True)  # notifications
    sign_in_with_email()
    tap_first("The baby's here!", timeout_seconds=30, optional=True)  # due-date path only
    tap_first("Next", timeout_seconds=30, optional=True)  # "When was your baby born?" keeps today
    type_into_text_field("Leo")  # the baby's name
    tap_first("Next")
    tap_first("Next")  # a photo of the baby
    tap_first("Next")  # Is this correct?
    wait_for_node("Crunching your data", "the data crunching screen", 120)
    # Education carousel, onboarding paywall and testimonials: swipe and tap forward
    # until the welcome screen, dismissing the paywall with its X.
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        labels = labels_on_screen()
        if "Welcome to Napper" in labels:
            break
        if PAYWALL_TITLE in labels:
            shell(CLOSE_PAYWALL_X)
        elif any(label in labels for label in ("Next", "Continue")):
            tap_first("Next", "Continue", timeout_seconds=10)
        else:
            shell("input swipe 540 1800 540 600 300")
        time.sleep(3)
    tap_first("Let\u2019s go")


def reach_home():
    """Walks the morning wake-up tutorial and the planning questions to the home screen."""
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        labels = labels_on_screen()
        if any(anchor in labels for anchor in HOME_ANCHORS):
            return
        if "Has baby woken up for the day?" in labels:
            tap_first("Yes", timeout_seconds=10)
        elif any("First up: the morning wake-up" in label for label in labels):
            shell("input tap 540 1315")  # the tutorial's highlighted sun icon
        elif any(label.startswith("Wake-up,") for label in labels):
            shell("input tap 540 2110")  # confirm the suggested wake-up time
        elif any("target bedtime?" in label for label in labels):
            tap_first("No", timeout_seconds=10)  # the free path taps Yes into the paywall
        elif PAYWALL_TITLE in labels:
            shell(CLOSE_PAYWALL_X)
        elif any(label in labels for label in ("Looks good", "Continue", "Next")):
            tap_first("Looks good", "Continue", "Next", timeout_seconds=10)
        else:
            time.sleep(3)


def launch(seeded=False):
    shell("input keyevent KEYCODE_WAKEUP")
    time.sleep(1)
    shell("input swipe 540 1800 540 600 200")  # dismiss the keyguard
    time.sleep(1)
    shell("input keyevent 82")
    shell(f"am force-stop {PACKAGE}")
    # monkey's launcher-activity cache goes stale across reinstalls; resolve it fresh.
    activity = adb("shell", f"cmd package resolve-activity --brief {PACKAGE}").strip().splitlines()[-1]
    shell(f"am start -n {activity}")
    if seeded:
        # Seeded data carries a signed-in account: straight past onboarding to home.
        wait_until(home_reached, "the home screen", 120)
    else:
        wait_for_node("Create a new baby profile", "the welcome screen", 120)


def home_reached():
    labels = labels_on_screen()
    return any(anchor in labels for anchor in HOME_ANCHORS) or None


def seed_app_data(seed_data):
    """Untars a rooted phone's copy of the app's data directory into the fresh install.

    The app uid can shift with every (un)install, so ownership is re-applied from the
    package manager afterwards — a stale owner means SQLITE_CANTOPEN crashes on launch.
    """
    adb("root", check=False)
    time.sleep(3)
    wait_until(lambda: is_running(), "adbd to come back after adb root", 30)
    adb("push", str(seed_data), SEED_REMOTE)
    shell(f"mkdir -p /data/data/{PACKAGE} && tar xzf {SEED_REMOTE} -C /data/data/{PACKAGE}")
    match = re.search(r"uid:(\d+)", adb("shell", f"pm list packages -U {PACKAGE}"))
    if not match:
        raise RuntimeError("could not resolve the app uid after install")
    uid = match.group(1)
    shell(f"chown -R {uid}:{uid} /data/data/{PACKAGE}")
    shell(f"find /data/data/{PACKAGE} -type d -exec chmod 700 {{}} +")
    log(f"seeded {seed_data.name} with uid {uid}")


def patch(stock_bundle, patches, working_directory):
    patched_apk = working_directory / "patched.apk"
    report = working_directory / "report.json"
    subprocess.run(
        ["morphe-desktop", "patch", "--patches", patches, "--exclusive", "--enable", PATCH_NAME,
         "--result-file", report, "--out", patched_apk, "--temporary-files-path", working_directory / "patching",
         stock_bundle],
        check=True,
    )
    applied_patches = json.loads(report.read_text())["appliedPatches"]
    if applied_patches != [PATCH_NAME]:
        raise RuntimeError(f"Expected only '{PATCH_NAME}' to be applied, got {applied_patches}")
    return patched_apk


def install(patched_apk):
    # Morphe's signing key differs from the store's, so the app needs a clean install;
    # a split app may come back from the patcher as a zip of APKs rather than one merged APK.
    adb("uninstall", PACKAGE, check=False)
    split_apks = []
    if zipfile.is_zipfile(patched_apk):
        with zipfile.ZipFile(patched_apk) as archive:
            split_apks = [member for member in archive.namelist() if member.endswith(".apk")]
        if split_apks:
            with tempfile.TemporaryDirectory() as directory:
                with zipfile.ZipFile(patched_apk) as archive:
                    split_apks = [str(archive.extract(member, directory)) for member in split_apks]
                adb("install-multiple", *split_apks)
            return
    adb("install-multiple", patched_apk)


def prepare_emulator(patched_apk, seed_data=None):
    digest = hashlib.sha256(
        f"{SNAPSHOT_VERSION} {PACKAGE} {seed_data or ''} {patched_apk.read_bytes()}".encode()).hexdigest()
    snapshot = f"napper-ready-{digest[:16]}"
    create_avd_if_missing()
    if snapshot in snapshot_names():
        if is_running():
            load_snapshot(snapshot)
        else:
            start("-snapshot", snapshot)
        return
    if is_running():
        stop()
    start("-no-snapshot-load", "-wipe-data")
    for animation in ["window_animation_scale", "transition_animation_scale", "animator_duration_scale"]:
        shell(f"settings put global {animation} 0")
    install(patched_apk)
    if seed_data is not None:
        seed_app_data(seed_data)
        launch(seeded=True)
    else:
        launch()
        tap_first("Create a new baby profile")
        complete_onboarding()
        wait_until(home_reached, "the home screen", 120)
    shell("input keyevent HOME")
    save_snapshot(snapshot)


def main():
    parser = argparse.ArgumentParser(description="Checks in an emulator that the Napper patch unlocks premium.")
    parser.add_argument("stock_bundle", type=Path, help="unpatched Napper as .apks, .apkm or .xapk")
    parser.add_argument("patches", type=Path, help="patch bundle to test, an .mpp file")
    parser.add_argument("--seed-data", type=Path,
                        help="root-copied Napper data directory (.tgz) to seed a signed-in account instead of running onboarding")
    parser.add_argument("--keep-emulator", action="store_true", help="leave the emulator running afterwards")
    arguments = parser.parse_args()

    with tempfile.TemporaryDirectory() as directory:
        working_directory = Path(directory)
        patched_apk = patch(arguments.stock_bundle, arguments.patches, working_directory)
        try:
            prepare_emulator(patched_apk, arguments.seed_data)
            launch(seeded=arguments.seed_data is not None)
            if arguments.seed_data is None:
                reach_home()
            wait_until(home_reached, "the home screen", 120)
            home_unlocked = find_node(UPGRADE_CARD) is None
            dismiss_share_modal()
            shell(TRENDS_TAB_TAP)
            try:
                wait_until(lambda: TRENDS_ANCHOR in labels_on_screen(), "the Trends screen", 60)
                trends_opened = True
            except TimeoutError:
                trends_opened = False
            trends_unlocked = trends_opened and TRENDS_UPSELL not in labels_on_screen() and TRENDS_TRIAL not in labels_on_screen()
            passed = home_unlocked and trends_unlocked
            outcome = ("PASS" if passed else "FAIL") + (
                f": home has no '{UPGRADE_CARD}' ({home_unlocked}) and Trends has no '{TRENDS_UPSELL}' ({trends_unlocked})"
            )
            print(outcome, flush=True)
        finally:
            if not arguments.keep_emulator:
                stop()
    raise SystemExit(0 if passed else 1)


if __name__ == "__main__":
    main()