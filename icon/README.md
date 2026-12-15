# Графика ExManga

Значок каталога и пакета берётся из `icon/eu.kanade.tachiyomi.extension.ru.exmanga.png`. В ветке repo он публикуется по пути `kuchie/icon/eu.kanade.tachiyomi.extension.ru.exmanga.png`. Новая иллюстрация создана в режиме генерации по тексту (ImageGen), затем приведена к размеру 192 × 192.

<details><summary>Исходный запрос для значка</summary>

Square 1:1 original app icon artwork for the ExManga manga reader. A beautifully simple, bold, folded-paper monogram merging an open manga book with a capital M. Two chunky chiseled page shapes and one small coral red ribbon bookmark on the right, with a precise V notch. Luminous ivory left page and rich periwinkle lavender right page. Make a crisp diagonal negative space fold at the spine. Minimal Japanese graphic design, harmonious geometry, slight tactile gradient depth, impeccable silhouette and contrast, instantly readable at 32px. The centered mark occupies about 76 percent of the width and 68 percent of the height. The background is full bleed, a dark midnight indigo with gentle lighting, edge to edge, NO rounded app tile inside the image. No frame, no surrounding white, no cast shadow outside, no attached text, numbers, lines of text, characters, faces, stars, emojis or embellishments. A single finished small-size logo asset, front on.

</details>

Иконки для описания нарисованы в SVG с прозрачным фоном. Синяя эмблема выполнена по мотивам [знака ReManga](https://remanga.org/icon.png). Монета с буквой R, книга, календарь и ползунки разработаны для расширения. Чтобы обновить PNG после редактирования, запустите в корне проекта с Inkscape и ImageMagick 7.

```bash
for svg in icon/card/*.svg; do
  inkscape "$svg" -w 60 -h 60 --export-type=png -o - | magick png:- -strip +dither -colors 48 -define png:compression-level=9 "${svg%.svg}.png"
done
```

Сборка встраивает эти PNG в расширение. При открытии описания Kuchie не обращается к серверу за иконками.
