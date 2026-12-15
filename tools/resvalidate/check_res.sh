#!/data/data/com.termux/files/usr/bin/bash
# Local resource check for the :app module (Termux, no Gradle, no JDK).
# Compiles app/src/main/res and every dependency's res with aapt2 and links them, which catches
# missing ids/drawables/styles/attrs, bad parents, malformed XML. It does NOT check Kotlin.
#
# One-time setup:
#   pkg install aapt2 python
#   mkdir -p $TMPDIR/m3e && cd $TMPDIR/m3e
#   python3 -I <repo>/tools/resvalidate/resolve_libs.py libs \
#     com.google.android.material:material:1.14.0 androidx.appcompat:appcompat:1.8.0 \
#     androidx.constraintlayout:constraintlayout:2.2.2 androidx.core:core-ktx:1.19.1 \
#     androidx.camera:camera-view:1.7.0 androidx.camera:camera-core:1.7.0
# Run:   bash tools/resvalidate/check_res.sh [res-dir]   (/storage is noexec; "aapt2 link exit: 0" = ok)
# Versions must follow gradle/libs.versions.toml. /system/framework/framework-res.apk is the device's
# own framework (its "No package ID 7f" warnings are filtered out).
set -u
W=$TMPDIR/m3e
REPO=/storage/emulated/0/Download/Vcam
RES=${1:-$REPO/app/src/main/res}
OUT=$W/work; rm -rf $OUT; mkdir -p $OUT/libs
# 1. libs (compile once, cached)
mkdir -p $W/libflat
args=()
for d in $W/libs/*/; do
  n=$(basename $d)
  [ -d $d/res ] || continue
  [ -n "$(ls -A $d/res 2>/dev/null)" ] || continue
  if [ ! -f $W/libflat/$n.zip ]; then
    aapt2 compile --dir $d/res -o $W/libflat/$n.zip 2>&1 | head -3
  fi
  args+=(-R $W/libflat/$n.zip)
done
# 2. app (+ Gradle-generated resValues stub)
mkdir -p $OUT/gen/values
printf '<resources><string name="app_name">Vcam</string></resources>' > $OUT/gen/values/gen.xml
aapt2 compile --dir $OUT/gen -o $OUT/gen.zip 2>&1 | head -5
aapt2 compile --dir $RES -o $OUT/app.zip 2>&1 | head -40 || exit 1
# 3. manifest copy with package
python3 -I - <<PY
import re
m=open('$REPO/app/src/main/AndroidManifest.xml',encoding='utf8').read()
if 'package=' not in m.split('>',2)[1] if False else True:
    m=re.sub(r'<manifest ', '<manifest package="app.grapheneos.camera" ', m, count=1)
open('$OUT/AndroidManifest.xml','w',encoding='utf8').write(m)
PY
aapt2 link -I /system/framework/framework-res.apk --manifest $OUT/AndroidManifest.xml \
  --min-sdk-version 29 --target-sdk-version 37 --auto-add-overlay --no-auto-version \
  "${args[@]}" -R $OUT/gen.zip -R $OUT/app.zip -o $OUT/out.apk --output-text-symbols $OUT/R.txt \
  > $OUT/link.log 2>&1
RC=$?
grep -v "No package ID" $OUT/link.log | head -${LINES_MAX:-60}
echo "aapt2 link exit: $RC"
