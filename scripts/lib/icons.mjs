#!/usr/bin/env node
/**
 * Turns the PWA icon into the Android launcher icon set.
 *
 * Densities follow the standard launcher sizes (48dp), and the adaptive icon
 * uses a 108dp foreground with the artwork kept inside the 72dp safe zone on a
 * pure #000000 background, matching the app's black theme.
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { decodePng, encodePng, padSquare, resizeSquare, roundMask } from './png.mjs';

const DENSITIES = [
  { name: 'mdpi', legacy: 48, adaptive: 108 },
  { name: 'hdpi', legacy: 72, adaptive: 162 },
  { name: 'xhdpi', legacy: 96, adaptive: 216 },
  { name: 'xxhdpi', legacy: 144, adaptive: 324 },
  { name: 'xxxhdpi', legacy: 192, adaptive: 432 }
];

const ADAPTIVE_ICON = `<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
`;

/**
 * @param {string} resDir android/app/src/main/res
 * @param {string} iconPath the highest resolution PWA icon
 * @returns {string[]} generated files, relative to resDir
 */
export function generateLauncherIcons(resDir, iconPath) {
  if (!existsSync(iconPath)) throw new Error('missing source icon: ' + iconPath);

  const source = decodePng(readFileSync(iconPath));
  const written = [];

  const write = (relative, buffer) => {
    const target = join(resDir, relative);
    mkdirSync(join(target, '..'), { recursive: true });
    writeFileSync(target, buffer);
    written.push(relative.split('\\').join('/'));
  };

  for (const density of DENSITIES) {
    const legacy = resizeSquare(source, density.legacy);
    write(`mipmap-${density.name}/ic_launcher.png`, encodePng(legacy));
    write(`mipmap-${density.name}/ic_launcher_round.png`, encodePng(roundMask(legacy)));

    /* 108dp canvas, artwork inside the 72dp safe zone (66.6%). */
    const art = resizeSquare(source, Math.round(density.adaptive * 0.66));
    write(
      `mipmap-${density.name}/ic_launcher_foreground.png`,
      encodePng(padSquare(art, density.adaptive, art.width))
    );
  }

  write('mipmap-anydpi-v26/ic_launcher.xml', Buffer.from(ADAPTIVE_ICON, 'utf8'));
  write('mipmap-anydpi-v26/ic_launcher_round.xml', Buffer.from(ADAPTIVE_ICON, 'utf8'));
  write(
    'values/ic_launcher_background.xml',
    Buffer.from(
      '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#000000</color>\n</resources>\n',
      'utf8'
    )
  );

  return written;
}
