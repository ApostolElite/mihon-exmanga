"""Linux x86_64, Java 21, Python 3.10+ and curl. Dependencies verified before use."""
import base64, concurrent.futures, hashlib, json, os, shutil, subprocess, sys, zipfile
from pathlib import Path
from xml.etree import ElementTree
os.chdir(Path(__file__).resolve().parent)
def run(*a, **kwargs):
    return subprocess.run(list(map(str,a)),check=True,**kwargs)
def digest(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()
cache=Path('.cache')
cache.mkdir(exist_ok=True)
build=Path('build')
build.mkdir(exist_ok=True)
lock=json.loads(Path('tools/lock.json').read_text())
def resolve(key):
    sha,url=lock[key]
    dest=cache/key
    if not dest.exists():
        run('curl','-fsSL','--retry','2',url,'-o',dest)
    if digest(dest)!=sha:
        raise ValueError(f'Checksum failed: {key}')
with concurrent.futures.ThreadPoolExecutor(6) as pool:
    list(pool.map(resolve,lock))
for archive,member,file in [('extensions-lib.aar','classes.jar','api.jar'),('preference.aar','classes.jar','pref.jar'),('aapt2-linux.jar','aapt2','aapt2')]:
    with zipfile.ZipFile(cache/archive) as z:
        (build/file).write_bytes(z.read(member))
aapt=build/'aapt2'
aapt.chmod(0o755)
cp=':'.join([str(cache/k) for k in lock if k.endswith('.jar')]+['build/pref.jar','build/api.jar'])
icons = build/'CardIcons.kt'
icons.write_text('package eu.kanade.tachiyomi.extension.ru.exmanga\n' + ''.join(
    f'internal const val ICON_{file.stem.upper()} = "{base64.b64encode(file.read_bytes()).decode()}"\n'
    for file in sorted(Path('icon/card').glob('*.png'))
))
def kotlin(out,*src):
    run('java','-cp',cp,'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','1.8','-classpath',cp,icons,*src,'-d',build/out)
kotlin('checks.jar','Reader.kt','ChapterShare.kt','CatalogOptions.kt','ChapterDisplay.kt','test/ReaderTest.kt','tools/Sign.kt')
run('java','-cp',cp+':build/checks.jar','eu.kanade.tachiyomi.extension.ru.exmanga.ReaderTestKt',*sys.argv[1:])
kotlin('source.jar','ExManga.kt','ExMangaAccount.kt','ExSessionStore.kt','Reader.kt','ChapterShare.kt','CatalogOptions.kt','ChapterDisplay.kt','ReMangaClient.kt','Catalog.kt','ReMangaActions.kt')
run('java','-cp','.cache/r8.jar','com.android.tools.r8.D8','--min-api','26','--output',build,'--classpath','build/api.jar','--classpath','build/pref.jar','--lib','.cache/android.jar','--classpath','.cache/kotlin-stdlib.jar','build/source.jar')
pkg=ElementTree.parse('AndroidManifest.xml').getroot().get('package')
drawable=build/'res/drawable'
drawable.mkdir(parents=True,exist_ok=True)
shutil.copyfile(f'icon/{pkg}.png',drawable/'icon.png')
run(aapt,'compile','--dir','build/res','-o','build/res.zip')
run(aapt,'link','-I','.cache/android.jar','--manifest','AndroidManifest.xml','-o','build/unsigned.apk','build/res.zip')
with zipfile.ZipFile('build/unsigned.apk','a') as z:
    z.write('build/classes.dex','classes.dex',compress_type=zipfile.ZIP_DEFLATED)
if not os.environ.get('KEY_FILE') or not os.environ.get('KEY_PASS'):
    print("Unsigned APK: build/unsigned.apk")
    sys.exit(0)
out=build/'ExManga.apk'
sig=run('java','-cp',cp+':build/checks.jar','SignKt',os.environ['KEY_FILE'],'build/unsigned.apk',out,stdout=subprocess.PIPE,text=True).stdout.strip()
print('Verified signing certificate:',sig)
print('APK SHA-256:',digest(out))
