#!/bin/bash
# Build SurroundMe APK (formerly Beats Passthrough; package/repo unchanged) without Gradle: aapt2 + javac + d8 + zipalign + apksigner
set -e
cd "$(dirname "$0")"
export JAVA_HOME="$HOME/workspace/tools/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$HOME/workspace/tools/android-sdk"
BT="$ANDROID_HOME/build-tools/34.0.0"
AJAR="$ANDROID_HOME/platforms/android-34/android.jar"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$PWD/build-tmp"
rm -rf build-tmp
mkdir -p build-tmp/classes build-tmp/dex

# Launcher icon: generic headphones listening to sound waves around them,
# flat simple shapes, no brand logo (non-AI look).
python3 - <<'PYEOF'
from PIL import Image, ImageDraw, ImageFont
import os, math

def draw_icon(S):
    im = Image.new("RGBA", (S, S), (0,0,0,0))
    dr = ImageDraw.Draw(im)
    # flat solid background, simple shapes only (non-AI look)
    dr.rectangle([0,0,S,S], fill=(14,14,18,255))
    mask = Image.new("L",(S,S),0)
    ImageDraw.Draw(mask).rounded_rectangle([0,0,S-1,S-1], radius=S//4, fill=255)
    bg = Image.new("RGBA",(S,S),(0,0,0,0)); bg.paste(im,(0,0),mask); im=bg
    dr = ImageDraw.Draw(im)
    cx, cy = S*0.50, S*0.54
    green=(46,230,107,255); white=(242,242,245,255); dark=(11,11,15,255)
    # sound waves around: arcs both sides, listening
    for side in (-1,1):
        for i,r in enumerate([0.38,0.48]):
            R=S*r; w=max(3,int(S*0.028))
            box=[cx-R,cy-R,cx+R,cy+R]
            if side<0:
                dr.arc(box,start=125,end=235,fill=green,width=w)
            else:
                dr.arc(box,start=-55,end=55,fill=green,width=w)
    # headband
    bw=int(S*0.075)
    dr.arc([S*0.24,S*0.16,S*0.76,S*0.78],start=180,end=360,fill=white,width=bw)
    # ear cups
    for x0 in (0.165,0.665):
        dr.rounded_rectangle([S*x0,S*0.46,S*(x0+0.17),S*0.80],radius=S*0.07,fill=white)
        dr.rounded_rectangle([S*(x0+0.02),S*0.49,S*(x0+0.15),S*0.77],radius=S*0.05,fill=dark)
    # generic ear-cup dot (no brand logo)
    dr.ellipse([S*0.72,S*0.60,S*0.78,S*0.66],fill=green)
    dr.ellipse([S*0.22,S*0.60,S*0.28,S*0.66],fill=green)
    # center dot / mic point
    dr.ellipse([cx-S*0.022,cy-S*0.022,cx+S*0.022,cy+S*0.022],fill=green)
    return im

for name,size in [("mdpi",48),("hdpi",72),("xhdpi",96),("xxhdpi",144),("xxxhdpi",192)]:
    d=f"res/mipmap-{name}"; os.makedirs(d,exist_ok=True)
    icon=draw_icon(size*4).resize((size,size),Image.LANCZOS)
    icon.save(f"{d}/ic_launcher.png")
    mask=Image.new("L",(size,size),0); ImageDraw.Draw(mask).ellipse((0,0,size,size),fill=255)
    out=Image.new("RGBA",(size,size),(0,0,0,0)); out.paste(icon,(0,0),mask)
    out.save(f"{d}/ic_launcher_round.png")
os.makedirs("docs",exist_ok=True)
draw_icon(512).save("docs/icon.png")
print("icons done")
PYEOF

"$BT/aapt2" compile --dir res -o build-tmp/res.zip
"$BT/aapt2" link -o build-tmp/unsigned.apk -I "$AJAR" --manifest AndroidManifest.xml \
  build-tmp/res.zip --min-sdk-version 19 --target-sdk-version 34 \
  --version-code 11 --version-name 1.10
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -cp "$AJAR" \
  -d build-tmp/classes src/com/tookus/beatspassthrough/*.java
"$BT/d8" --lib "$AJAR" --min-api 19 --output build-tmp/dex \
  $(find build-tmp/classes -name '*.class')
cd build-tmp && zip -q unsigned.apk -j dex/classes.dex && cd ..
"$BT/zipalign" -f 4 build-tmp/unsigned.apk build-tmp/aligned.apk

mkdir -p release "$HOME/workspace/your_files"
if [ ! -f release/beats-passthrough.keystore ]; then
  PASS=$(head -c 24 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24)
  printf '%s' "$PASS" > release/keystore-password.txt
  chmod 600 release/keystore-password.txt
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore release/beats-passthrough.keystore \
    -alias beatspassthrough -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$PASS" -keypass "$PASS" \
    -dname "CN=Beats Passthrough,O=Justin Greene,C=US" >/dev/null 2>&1
  echo "generated own release keystore (password kept local, not in repo)"
fi
PASS=$(cat release/keystore-password.txt)
"$BT/apksigner" sign --ks release/beats-passthrough.keystore \
  --ks-key-alias beatspassthrough --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$HOME/workspace/your_files/SurroundMe.apk" build-tmp/aligned.apk
"$BT/apksigner" verify --verbose "$HOME/workspace/your_files/SurroundMe.apk" | head -6
"$BT/aapt2" dump badging "$HOME/workspace/your_files/SurroundMe.apk" | head -8
ls -lh "$HOME/workspace/your_files/SurroundMe.apk"
sha256sum "$HOME/workspace/your_files/SurroundMe.apk"

cp "$HOME/workspace/your_files/SurroundMe.apk" "$HOME/workspace/your_files/Beats-Passthrough.apk"
ls -lh "$HOME/workspace/your_files/SurroundMe.apk"
