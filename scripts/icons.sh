#!/usr/bin/env bash
# Todos los iconos salen de cuatro SVG: public/icon.svg (el de siempre) y los de icon/ — maskable
# (a sangre, motivo en la zona segura), brand (barra superior) y notify (silueta blanca para la barra
# de estado de Android, que solo mira el alfa). Necesita inkscape e ImageMagick.
#   bash scripts/icons.sh
set -euo pipefail
cd "$(dirname "$0")/.."
R=android/app/src/main/res
png () { inkscape "$1" -w "$2" -h "$2" -o "$3" >/dev/null 2>&1; }
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
# Web
png public/icon.svg 192 public/icons/icon-192.png
png public/icon.svg 512 public/icons/icon-512.png
png icon/maskable.svg 512 public/icons/icon-maskable-512.png
for s in 16 32 48 64; do png public/icon.svg $s "$tmp/$s.png"; done
convert "$tmp/16.png" "$tmp/32.png" "$tmp/48.png" "$tmp/64.png" public/favicon.ico
# Android: el de siempre, el adaptable (el motivo de maskable en los 72 dp visibles de 108) y el de los avisos
for d in mdpi:48:24 hdpi:72:36 xhdpi:96:48 xxhdpi:144:72 xxxhdpi:192:96; do
  IFS=: read -r q l n <<< "$d"
  png public/icon.svg "$l" "$R/mipmap-$q/ic_launcher.png"
  mkdir -p "$R/drawable-$q"; png icon/notify.svg "$n" "$R/drawable-$q/ic_notify.png"
done
sed 's|<rect width="120" height="120" fill="url(#g)"/>||' icon/maskable.svg > "$tmp/fg.svg"
png "$tmp/fg.svg" 288 "$tmp/fg.png"
convert "$tmp/fg.png" -background none -gravity center -extent 432x432 "$R/mipmap-xxxhdpi/ic_launcher_foreground.png"
png icon/brand.svg 192 "$R/drawable/messenger_brand.png"
# iOS: sin esquinas ni transparencia (las redondea el sistema)
sed 's| rx="26"||' public/icon.svg > "$tmp/ios.svg"; png "$tmp/ios.svg" 1024 "$tmp/ios.png"
convert "$tmp/ios.png" -background white -alpha remove -alpha off ios/Messenger/Assets.xcassets/AppIcon.appiconset/icon-1024.png
png icon/brand.svg 192 ios/Messenger/Assets.xcassets/Brand.imageset/Brand.png
