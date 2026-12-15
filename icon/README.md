# Значки ExManga и ReManga

Это стороннее расширение для Kuchie и Mihon. Знаки принадлежат соответствующим сервисам. В версии 1.6.11 используются следующие исходники.

| Где видно | Файл в проекте | Источник |
| --- | --- | --- |
| Каталог Kuchie и значок расширения | [PNG 128 × 128](eu.kanade.tachiyomi.extension.ru.exmanga.png) | Файл `images/icon_128.png` из браузерного расширения [ExManga 4.6.1](https://exmanga.org/) без изменений |
| Строка ExManga | [PNG 48 × 48](card/exmanga.png) | `images/icon_48.png` из того же архива, PNG сжат без потерь |
| Строка ReManga | [PNG 48 × 48](card/remanga.png) | Кадр 48 × 48 из [favicon.ico сайта ReManga](https://remanga.org/favicon.ico) |
| Покупка главы | [SVG](card/coin.svg) · [PNG 60 × 60](card/coin.png) | SVG из кнопки «Открыть за 20» в [главе 252](https://remanga.org/manga/%3C17.06.2026%3Efull-level-hero-is-returning_/2819205/) на ReManga, элемент с `data-testid="coins_buy_chapter_btn"` |

Значки календаря и настроек относятся к интерфейсу расширения. Сборка встраивает файлы `card/*.png` в описание. Kuchie отображает их в размере 20 × 20 без дополнительных сетевых запросов.

## Проверка исходников

Архив `exmanga_4.6.1.zip` доступен по ссылке из [списка версий ExManga](https://exmanga.org/api/version). Адрес загрузки временный. Сверить загруженные файлы можно по SHA-256.

```text
81ed6edebced024394b578ff79c9b0dadd60ed4eaace1805bd31450d4424245f  exmanga_4.6.1.zip
358780792f2b8005f640978126599c689ff88e2ee01c700dd0efc3415df4b193  favicon.ico
8ae8e5a6fd4ab40e1021c897405db716aeb7377544360147088ba9843754cc3b  card/coin.svg
```

Сохраните архив и favicon.ico в этом каталоге. Для проверки логотипов и рендера монеты нужны unzip, ImageMagick 7 и Inkscape. Для каждого сравнения ожидается ноль отличающихся пикселей.

```bash
unzip -p exmanga_4.6.1.zip images/icon_128.png | cmp - eu.kanade.tachiyomi.extension.ru.exmanga.png
unzip -p exmanga_4.6.1.zip images/icon_48.png | magick compare -metric AE png:- card/exmanga.png null:
magick compare -metric AE 'favicon.ico[0]' card/remanga.png null:
inkscape card/coin.svg -w 60 -h 60 --export-type=png -o - | magick compare -metric AE png:- card/coin.png null:
```
