"""Offline regression tests: no requests, credentials, or real mail."""
import base64
import contextlib
import io
import unittest
from unittest.mock import patch

import gmail_support_bot as bot


class SupportMailTest(unittest.TestCase):
    subject = "Re: [GitHub Support] Request received (#1234567)"
    text = "WKAppBot installation failed; please help with the error."

    def test_platform_sender_domains_without_automation_headers(self):
        for sender in (
            "GitHub <support@githubsupport.com>",
            "Support agent <agent@tickets.githubsupport.com>",
            "Support agent <agent@support.github.com>",
            "GitHub <notifications@github.com>",
            "Support agent <agent@GitHubSupport.COM>",
        ):
            with self.subTest(sender=sender):
                self.assertFalse(bot.support_eligible({}, self.subject, self.text, sender))

    def test_real_customer_can_mention_github_support(self):
        for sender in ("person@example.com", "agent@notgithubsupport.com",
                       "agent@githubsupport.com.example.com"):
            with self.subTest(sender=sender):
                self.assertTrue(bot.support_eligible(
                    {}, "WKAppBot installation failed", self.text, sender))

    def test_missing_automation_header_still_prevents_all_mail_mutations(self):
        body = base64.urlsafe_b64encode(self.text.encode()).decode()
        message = {
            "threadId": "synthetic-ticket",
            "payload": {
                "mimeType": "text/plain",
                "headers": [
                    {"name": "From", "value": "GitHub <support@githubsupport.com>"},
                    {"name": "Subject", "value": self.subject},
                    {"name": "Message-ID", "value": "<synthetic@example.test>"},
                ],
                "body": {"data": body},
            },
        }

        def fake_gmail(path, method="GET", body=None):
            self.assertEqual(method, "GET")
            if path.startswith("messages?"):
                return {"messages": [{"id": "synthetic"}]}
            if path == "messages/synthetic?format=full":
                return message
            self.fail(f"Unexpected Gmail request: {path}")

        with patch.object(bot, "gmail", side_effect=fake_gmail) as gmail,                 patch.object(bot, "generate_reply") as generate,                 patch.object(bot, "DRY_RUN", False), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(bot.process_emails(), 0)
        self.assertEqual(gmail.call_count, 2)
        generate.assert_not_called()

    def test_automated_acknowledgments_stay_blocked_for_other_domains(self):
        self.assertFalse(bot.support_eligible(
            {"auto-submitted": "auto-generated"}, self.subject, self.text, "person@example.com"))


if __name__ == "__main__":
    unittest.main()
