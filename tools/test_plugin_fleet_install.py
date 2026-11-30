import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
spec = importlib.util.spec_from_file_location('installer', Path(__file__).with_name('install-plugin-fleet.py'))
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)
SOURCE = 'a' * 40


def jar(path, name, version='1', main='example.Main'):
    with zipfile.ZipFile(path, 'w') as archive:
        archive.writestr('plugin.yml', f'name: {name}\nversion: {version}\nmain: {main}\n')


class Service:
    def __init__(self, active=True, fail_start=False):
        self.active, self.fail_start, self.calls = active, fail_start, []

    def __call__(self, *args):
        self.calls.append(args)
        status, text = 0, ''
        if args[0] == 'show':
            text = ('active\n' if self.active else 'inactive\n') if '--property=ActiveState' in args else 'loaded\n'
        elif args[0] == 'is-active':
            status = 0 if self.active else 3
        elif args[0] == 'stop':
            self.active = False
        elif args[0] == 'start':
            if self.fail_start:
                self.fail_start = False; status = 1
            else:
                self.active = True
        return subprocess.CompletedProcess(args, status, stdout=text, stderr='')


class FleetInstallerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name); self.artifacts = self.base / 'artifacts'; self.artifacts.mkdir()
        self.root = self.base / 'game'; self.root.mkdir(); (self.root / 'server.properties').write_text('')
        self.plugins = self.root / 'plugins'; self.plugins.mkdir()
        jar(self.artifacts / 'DunerealmsGUI.jar', 'DunerealmsGUI', '2')
        jar(self.plugins / 'legacy-gui.jar', 'DunerealmsGUI', '1')
        jar(self.plugins / 'DuneNPC.jar', 'DuneNPC')
        jar(self.plugins / 'MCGUI.jar', 'MCGUI')
        self.inventory = {'mode':'gui-preserve-backends','servers': [{'id': 'test', 'root': str(self.root.resolve()), 'serviceUnit': 'test-game.service', 'artifacts': ['DunerealmsGUI.jar']}]}
        entry = dict(installer.identity(self.artifacts / 'DunerealmsGUI.jar'), filename='DunerealmsGUI.jar', sha256=installer.digest(self.artifacts / 'DunerealmsGUI.jar'))
        (self.artifacts / 'release-manifest.json').write_text(json.dumps({'sourceCommit': SOURCE, 'plugins': [entry]}))

    def deployment(self):
        return installer.plan(self.artifacts, self.inventory, SOURCE)

    def test_dunechest_fleet_requires_exact_lobby_and_planet_predecessors(self):
        check = installer.verify_dunechest_fleet_target
        incoming = installer.DUNECHEST_FLEET_JAR
        predecessor = installer.DUNECHEST_PLANET_PREDECESSOR
        lobby = Path('/opt/dunerealms/lobby')
        arrakis = Path('/opt/dunerealms/servers/arrakis')
        sigma = Path('/opt/dunerealms/servers/sigma_draconis_iv')
        check('lobby', lobby, 'dune-lobby.service', incoming, None)
        check('arrakis', arrakis, 'dune-arrakis.service', incoming, predecessor)
        check('sigma_draconis_iv', sigma, 'dune-sigma_draconis_iv.service', incoming, incoming)
        for target in (
            ('lobby', arrakis, 'dune-lobby.service', incoming, None),
            ('lobby', lobby, 'dune-lobby.service', incoming, predecessor),
            ('arrakis', arrakis, 'dune-arrakis.service', incoming, None),
            ('sigma_draconis_iv', sigma, 'dune-sigma_draconis_iv.service', incoming, predecessor),
            ('arrakis', arrakis, 'dune-arrakis.service', predecessor, predecessor),
        ):
            with self.subTest(target=target), self.assertRaises(ValueError):
                check(*target)

    def test_planning_is_read_only_and_requires_exact_source_and_hash(self):
        before = {p.name: p.read_bytes() for p in self.plugins.iterdir()}
        self.deployment()
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.plugins.iterdir()})
        with self.assertRaises(ValueError):
            installer.plan(self.artifacts, self.inventory, 'b' * 40)
        with (self.artifacts / 'DunerealmsGUI.jar').open('ab') as stream:
            stream.write(b'tampered')
        with self.assertRaises(ValueError):
            self.deployment()

    def test_replaces_by_identity_and_preserves_backend_and_third_party(self):
        preserved = {n: (self.plugins / n).read_bytes() for n in ('DuneNPC.jar', 'MCGUI.jar')}
        service = Service()
        receipts = installer.apply(self.deployment(), self.base / 'backups', service)
        self.assertFalse((self.plugins / 'legacy-gui.jar').exists())
        self.assertEqual(installer.identity(self.plugins / 'DunerealmsGUI.jar')['version'], '2')
        for name, value in preserved.items():
            self.assertEqual((self.plugins / name).read_bytes(), value)
        self.assertTrue(service.active)
        self.assertEqual(json.loads(Path(receipts[0]).read_text())['status'], 'installed-service-active')
        self.assertTrue((Path(receipts[0]).parent / 'legacy-gui.jar').is_file())

    def test_failed_start_restores_original_bytes_and_filename(self):
        before = {p.name: p.read_bytes() for p in self.plugins.iterdir()}
        service = Service(fail_start=True)
        with self.assertRaises(RuntimeError):
            installer.apply(self.deployment(), self.base / 'backups', service)
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.plugins.iterdir()})
        self.assertTrue(service.active)
        receipt = next((self.base / 'backups').rglob('receipt.json'))
        self.assertEqual(json.loads(receipt.read_text())['status'], 'rolled-back')

    def test_stopped_server_stays_stopped(self):
        service = Service(active=False)
        installer.apply(self.deployment(), self.base / 'backups', service)
        self.assertFalse(service.active)
        self.assertFalse(any(c[0] in ('stop', 'start') for c in service.calls))

    def test_no_invented_module_mapping_or_filename_collision(self):
        self.inventory['servers'][0]['artifacts'] = []
        with self.assertRaises(ValueError):
            self.deployment()
        self.inventory['servers'][0]['artifacts'] = ['DunerealmsGUI.jar']
        jar(self.plugins / 'DunerealmsGUI.jar', 'SomeOtherPlugin')
        with self.assertRaises(ValueError):
            self.deployment()

    def test_private_runtime_is_hash_pinned_and_installed_without_public_artifact(self):
        runtime = self.base / 'private-mcgui.jar'
        jar(runtime, 'MCGUI', '0.8.6', 'ai.resourcepack.ui.MCGUIPlugin')
        sha = installer.digest(runtime)
        self.inventory['privatePrerequisites'] = {'MCGUI': {'path': str(runtime.resolve()), 'sha256': sha}}
        self.inventory['servers'][0]['prerequisites'] = ['MCGUI']
        with self.assertRaises(ValueError):
            self.deployment()
        reviewed = dict(installer.PRIVATE_PREREQUISITES['MCGUI'], sha256=sha)
        with patch.dict(installer.PRIVATE_PREREQUISITES, {'MCGUI': reviewed}):
            deployment = self.deployment()
            installer.apply(deployment, self.base / 'backups', Service())
        self.assertEqual((self.plugins / 'MCGUI-0.8.6.jar').read_bytes(), runtime.read_bytes())
        self.assertFalse((self.artifacts / 'MCGUI-0.8.6.jar').exists())
        self.assertTrue((self.plugins / 'DuneNPC.jar').exists())

    def test_unknown_or_identity_mismatched_private_runtime_is_rejected(self):
        runtime = self.base / 'private-mcgui.jar'
        jar(runtime, 'DifferentPlugin', '0.8.6')
        sha = installer.digest(runtime)
        self.inventory['privatePrerequisites'] = {'MCGUI': {'path': str(runtime.resolve()), 'sha256': sha}}
        reviewed = dict(installer.PRIVATE_PREREQUISITES['MCGUI'], sha256=sha)
        with patch.dict(installer.PRIVATE_PREREQUISITES, {'MCGUI': reviewed}):
            with self.assertRaises(ValueError):
                self.deployment()
        self.inventory['privatePrerequisites'] = {'Unknown': {'path': str(runtime.resolve()), 'sha256': sha}}
        with self.assertRaises(ValueError):
            self.deployment()

    def test_gui_profile_rejects_backend_replacement_and_requires_explicit_mode(self):
        self.inventory.pop('mode')
        with self.assertRaises(ValueError):self.deployment()
        self.inventory['mode']='gui-preserve-backends'
        jar(self.artifacts/'Ess.jar','DuneEss')
        data=json.loads((self.artifacts/'release-manifest.json').read_text())
        data['plugins'].append(dict(installer.identity(self.artifacts/'Ess.jar'),filename='Ess.jar',sha256=installer.digest(self.artifacts/'Ess.jar')))
        (self.artifacts/'release-manifest.json').write_text(json.dumps(data))
        self.inventory['servers'][0]['artifacts'].append('Ess.jar')
        with self.assertRaisesRegex(ValueError,'retain working'):self.deployment()

    def test_transitional_service_is_rejected_before_any_stop_or_write(self):
        service = Service()
        def transitional(*args):
            if '--property=ActiveState' in args:
                return subprocess.CompletedProcess(args, 0, stdout='activating\n', stderr='')
            return service(*args)
        before = {p.name: p.read_bytes() for p in self.plugins.iterdir()}
        with self.assertRaises(RuntimeError):
            installer.apply(self.deployment(), self.base / 'backups', transitional)
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.plugins.iterdir()})
        self.assertFalse(any(c[0] == 'stop' for c in service.calls))

    def test_installation_rejects_files_changed_since_plan(self):
        deployment = self.deployment()
        (self.plugins / 'legacy-gui.jar').write_bytes(b'changed')
        service = Service()
        with self.assertRaises(ValueError):
            installer.apply(deployment, self.base / 'backups', service)
        self.assertFalse(any(c[0] == 'stop' for c in service.calls))


if __name__ == '__main__':
    unittest.main()
