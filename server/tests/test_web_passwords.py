import unittest

from server.app.web_passwords import (
    TOKEN, csrf_for, make_password, new_session_token, normalize_login, token_digest,
    validate_new_password, verify_password,
)


class WebPasswordTests(unittest.TestCase):
    def test_unique_salted_hash_and_exact_password(self):
        password = "synthetic-password-123"
        salt, digest = make_password(password)
        salt2, digest2 = make_password(password)
        self.assertEqual((len(salt), len(digest)), (16, 32))
        self.assertNotEqual(salt, salt2)
        self.assertNotEqual(digest, digest2)
        self.assertTrue(verify_password(password, salt, digest))
        self.assertFalse(verify_password(password + " ", salt, digest))

    def test_password_policy_bounds(self):
        for value in ("short", " " * 12, "x" * 129, "abcdefghijkl\0"):
            with self.subTest(value=len(value)), self.assertRaises(ValueError):
                validate_new_password(value)
        validate_new_password("a strong password")

    def test_normalized_login_and_reject_invalid_names(self):
        self.assertEqual(normalize_login("  Web.User-1 "), "web.user-1")
        for value in ("a", "*", "name/other", "name user", "نام", "x" * 33):
            with self.subTest(value=value), self.assertRaises(ValueError):
                normalize_login(value)

    def test_session_token_and_csrf_are_independent(self):
        one, two = new_session_token(), new_session_token()
        self.assertTrue(TOKEN.fullmatch(one))
        self.assertNotEqual(one, two)
        self.assertNotEqual(token_digest(one), token_digest(two))
        self.assertEqual(len(csrf_for(one)), 64)
        self.assertNotEqual(csrf_for(one), token_digest(one).hex())
        self.assertNotEqual(csrf_for(one), csrf_for(two))
