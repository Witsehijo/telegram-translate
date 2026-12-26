#!/usr/bin/env python3
"""Turns the built Telegram.ipa into TransGram.ipa: own bundle id and name, no extensions (they need a paid
Apple account to work), no signature. The sideloading tool signs it with the user's own Apple ID."""
import os, plistlib, shutil, subprocess, sys, tempfile

BUNDLE_ID = 'com.witsehijo.transgram'
NAME = 'Telegram Unofficial'

src, dst = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
work = tempfile.mkdtemp()
subprocess.check_call(['unzip', '-q', src, '-d', work])
payload = os.path.join(work, 'Payload')
app = os.path.join(payload, [n for n in os.listdir(payload) if n.endswith('.app')][0])
for name in ('PlugIns', 'Extensions', 'Watch', '_CodeSignature', 'embedded.mobileprovision', 'SC_Info'):
    path = os.path.join(app, name)
    if os.path.isdir(path):
        shutil.rmtree(path)
    elif os.path.exists(path):
        os.remove(path)
info_path = os.path.join(app, 'Info.plist')
with open(info_path, 'rb') as f:
    info = plistlib.load(f)
old_id = info['CFBundleIdentifier']
info['CFBundleIdentifier'] = BUNDLE_ID
info['CFBundleDisplayName'] = NAME
for t in info.get('CFBundleURLTypes', []):
    if 'CFBundleURLName' in t:
        t['CFBundleURLName'] = t['CFBundleURLName'].replace(old_id, BUNDLE_ID)
if 'BGTaskSchedulerPermittedIdentifiers' in info:
    info['BGTaskSchedulerPermittedIdentifiers'] = [i.replace(old_id, BUNDLE_ID) for i in info['BGTaskSchedulerPermittedIdentifiers']]
with open(info_path, 'wb') as f:
    plistlib.dump(info, f, fmt=plistlib.FMT_BINARY)
for root, dirs, files in os.walk(app):
    for d in list(dirs):
        if d.endswith('.lproj') and root == app:
            strings = os.path.join(root, d, 'InfoPlist.strings')
            if os.path.exists(strings):  # a localized CFBundleDisplayName would win over the one above
                with open(strings, 'rb') as f:
                    raw = f.read()
                try:
                    values = plistlib.loads(raw)
                except Exception:
                    values = plistlib.loads(subprocess.check_output(['plutil', '-convert', 'binary1', '-o', '-', strings]))
                values.pop('CFBundleDisplayName', None); values.pop('CFBundleName', None)
                with open(strings, 'wb') as f:
                    plistlib.dump(values, f, fmt=plistlib.FMT_BINARY)
if os.path.exists(dst):
    os.remove(dst)
subprocess.check_call(['zip', '-qry', dst, 'Payload'], cwd=work)
print('Packaged', dst, os.path.getsize(dst) // (1 << 20), 'MB; version', info.get('CFBundleShortVersionString'), 'min iOS', info.get('MinimumOSVersion'))
