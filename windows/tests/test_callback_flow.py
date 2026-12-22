from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

WINDOWS_DIR = Path(__file__).resolve().parents[1]
if str(WINDOWS_DIR) not in sys.path:
    sys.path.insert(0, str(WINDOWS_DIR))

from settings import AppSettings
from speaktype import SpeakTypeService


class CallbackFlowTests(unittest.TestCase):
    def setUp(self) -> None:
        self._td = tempfile.TemporaryDirectory()
        self.addCleanup(self._td.cleanup)
        self.app_dir = Path(self._td.name)
        self.service = SpeakTypeService(
            AppSettings(),
            app_dir_path=self.app_dir,
            release_sources=(),
        )

    def test_status_callback_installed_and_stable(self) -> None:
        callback = self.service.state.status_callback
        self.assertIsNotNone(callback)
        self.assertEqual(callback, self.service._dispatch_status_event)
        # "Stable" means the service keeps the same callback object installed.
        self.service.state.status("ping")
        self.assertIs(self.service.state.status_callback, callback)

    def test_status_dispatches_to_on_event_dynamically(self) -> None:
        seen: list[str] = []
        self.service.on_event = seen.append

        self.service.state.status("first")
        self.assertEqual(seen, ["first"])

        # Dynamic read: reassigning on_event after construction takes effect.
        seen2: list[str] = []
        self.service.on_event = seen2.append
        self.service.state.status("second")
        self.assertEqual(seen2, ["second"])
        self.assertEqual(seen, ["first"])

    def test_status_without_on_event_does_not_break(self) -> None:
        self.service.on_event = None
        self.service.state.status("no listener")
        self.assertTrue(
            any("no listener" in event for event in self.service.state.events)
        )

    def test_selected_status_notifies_when_enabled(self) -> None:
        notifications: list[str] = []
        self.service.notifier = notifications.append
        self.service.settings.show_notifications = True

        self.service.state.status("Phone paired successfully")

        self.assertIn("Phone paired successfully", notifications)

    def test_text_arrival_status_notifies_when_enabled(self) -> None:
        notifications: list[str] = []
        self.service.notifier = notifications.append
        self.service.settings.show_notifications = True

        self.service.state.status("Text was typed on the PC")

        self.assertIn("Text was typed on the PC", notifications)

    def test_routine_status_does_not_notify(self) -> None:
        notifications: list[str] = []
        self.service.notifier = notifications.append
        self.service.settings.show_notifications = True

        self.service.state.status("Listening on https://127.0.0.1:8765")
        self.service.state.status("Stopped")

        self.assertEqual(notifications, [])

    def test_selected_status_respects_show_notifications_false(self) -> None:
        notifications: list[str] = []
        self.service.notifier = notifications.append
        self.service.settings.show_notifications = False

        self.service.state.status("Phone paired successfully")
        self.service.state.status("Text was typed on the PC")

        self.assertEqual(notifications, [])

    def test_notify_plumbing_without_notifier_is_safe(self) -> None:
        self.service.notifier = None
        self.service.settings.show_notifications = True
        # Should not raise; plumbing is correct even with no notifier installed.
        self.service.state.status("Phone paired successfully")
        self.service.notify("Phone paired successfully")


if __name__ == "__main__":
    unittest.main()
