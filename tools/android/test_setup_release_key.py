import importlib.util
import pathlib
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('setup_release_key', pathlib.Path(__file__).with_name('setup_release_key.py'))
setup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(setup)


class SetupSafetyTests(unittest.TestCase):
    def test_existing_key_is_not_changed(self):
        with patch.object(setup, 'gh_list', side_effect=[{setup.KEY_SECRET: None, setup.PASSWORD_SECRET: None}, {setup.CERT_VAR: 'a'*64, setup.ALIAS_VAR: 'existing'}]), patch.object(setup, 'gh_set') as change, patch.object(setup, 'prompt_password') as pwd:
            setup.setup_key()
            change.assert_not_called()
            pwd.assert_not_called()

    def test_existing_unpinned_secret_blocks_replacement(self):
        with patch.object(setup, 'gh_list', side_effect=[{setup.KEY_SECRET: None}, {}]), patch.object(setup, 'gh_set') as change:
            with self.assertRaises(setup.SetupError):
                setup.setup_key()
            change.assert_not_called()

    def test_partial_setup_requires_original_key(self):
        with tempfile.TemporaryDirectory() as home, patch.object(setup, 'gh_list', side_effect=[{setup.PASSWORD_SECRET: None}, {setup.CERT_VAR: 'a'*64, setup.ALIAS_VAR: 'original'}]), patch.object(setup, 'create_key') as make, patch.object(setup, 'gh_set') as change:
            with self.assertRaises(setup.SetupError):
                setup.setup_key(home)
            make.assert_not_called()
            change.assert_not_called()

    def test_wrong_local_certificate_blocks_upload(self):
        with tempfile.TemporaryDirectory() as home:
            pathlib.Path(home, 'sms-read.p12').write_bytes(b'fake')
            with patch.object(setup, 'gh_list', side_effect=[{}, {setup.CERT_VAR: 'a'*64, setup.ALIAS_VAR: 'original'}]), patch.object(setup, 'prompt_password', return_value='fake-test-password'), patch.object(setup, 'cert_hash', return_value='b'*64), patch.object(setup, 'gh_set') as change:
                with self.assertRaises(setup.SetupError):
                    setup.setup_key(home)
                change.assert_not_called()

    def test_fresh_setup_creates_named_key_and_saves_secret_without_printing(self):
        with tempfile.TemporaryDirectory() as home:
            variables, secrets = {}, {}
            def read(kind):
                return (variables if kind == 'variable' else secrets).copy()
            def save(kind, name, value):
                (variables if kind == 'variable' else secrets)[name] = value.decode()
            def key(path, alias, password):
                self.assertEqual('my-key', alias)
                path.write_bytes(b'fake-fixture-only')
            with patch.object(setup, 'gh_list', side_effect=read), patch.object(setup, 'gh_set', side_effect=save), patch.object(setup, 'create_key', side_effect=key), patch.object(setup, 'cert_hash', return_value='c'*64), patch.object(setup, 'prompt_password', return_value='fake-test-password'), patch('builtins.input', return_value='my-key'):
                setup.setup_key(home)
            self.assertEqual('my-key', variables[setup.ALIAS_VAR])
            self.assertEqual('c'*64, variables[setup.CERT_VAR])
            self.assertEqual({setup.KEY_SECRET, setup.PASSWORD_SECRET}, set(secrets))

    def test_no_release_tag_if_ci_not_successful(self):
        with patch.object(setup, 'api', side_effect=[{'object': {'sha':'a'*40}}, {'workflow_runs': []}]) as api:
            with self.assertRaises(setup.SetupError):
                setup.publish()
            self.assertEqual(2, api.call_count)

    def test_existing_environment_with_other_reviewers_not_overwritten(self):
        env = {'deployment_branch_policy': {'custom_branch_policies':True, 'protected_branches':False}, 'protection_rules':[{'type':'required_reviewers','reviewers':[{'type':'User','reviewer':{'id':99}}]}]}
        with patch.object(setup,'api',return_value=env) as api:
            with self.assertRaises(setup.SetupError):
                setup.ensure_environment(1)
            self.assertTrue(all(call.args[1:] == () for call in api.call_args_list))

    def test_valid_alias(self):
        self.assertTrue(setup.alias_valid('sms-read-2026'))
        for invalid in ['', 'x y', '../../key', '--bad', 'x;bad']:
            self.assertFalse(setup.alias_valid(invalid))


if __name__ == '__main__':
    unittest.main()
