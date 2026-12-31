import os, re, shutil
here = os.path.dirname(os.path.abspath(__file__))
src = os.path.join(here, '..', 'android', 'app', 'src', 'main')
jdir = os.path.join(src, 'java', 'com', 'jomihisab', 'app')
os.makedirs(jdir, exist_ok=True)
for f in ('JomiNativePlugin.java', 'BackupReceiver.java', 'MainActivity.java', 'DocBackupService.java', 'SnapStore.java'):
    shutil.copy(os.path.join(here, f), os.path.join(jdir, f))
mf = os.path.join(src, 'AndroidManifest.xml')
m = open(mf, encoding='utf-8').read()
perms = ['android.permission.RECEIVE_BOOT_COMPLETED', 'android.permission.SCHEDULE_EXACT_ALARM', 'android.permission.USE_EXACT_ALARM', 'android.permission.POST_NOTIFICATIONS', 'android.permission.WAKE_LOCK', 'android.permission.FOREGROUND_SERVICE', 'android.permission.FOREGROUND_SERVICE_DATA_SYNC']
add = ''.join('    <uses-permission android:name="%s" />\n' % p for p in perms if p not in m)
m = m.replace('</manifest>', add + '</manifest>', 1)
rcv = '''        <receiver android:name=".BackupReceiver" android:exported="false">
            <intent-filter>
                <action android:name="com.jomihisab.app.BACKUP" />
                <action android:name="com.jomihisab.app.DOCBACKUP" />
                <action android:name="android.intent.action.BOOT_COMPLETED" />
                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
                <action android:name="android.intent.action.TIME_SET" />
                <action android:name="android.intent.action.TIMEZONE_CHANGED" />
            </intent-filter>
        </receiver>
'''
if 'BackupReceiver' not in m:
    m = m.replace('</application>', rcv + '    </application>', 1)
svc = '''        <service android:name=".DocBackupService" android:exported="false" android:foregroundServiceType="dataSync" />
'''
if 'DocBackupService' not in m:
    m = m.replace('</application>', svc + '    </application>', 1)
# older phones make the page shorter themselves when the keyboard opens; newer ones do it in MainActivity
if 'windowSoftInputMode' not in m:
    m = m.replace('android:name=".MainActivity"', 'android:name=".MainActivity"\n            android:windowSoftInputMode="adjustResize"', 1)
assert 'windowSoftInputMode' in m
open(mf, 'w', encoding='utf-8').write(m)
print(m)

# attached PDFs are opened from the app's cache folder, so the file provider must cover it
fp = os.path.join(src, 'res', 'xml', 'file_paths.xml')
if os.path.exists(fp):
    x = open(fp, encoding='utf-8').read()
    if 'cache-path' not in x:
        x = x.replace('</paths>', '    <cache-path name="jomi_cache" path="." />\n</paths>', 1)
        open(fp, 'w', encoding='utf-8').write(x)
    print(x)
