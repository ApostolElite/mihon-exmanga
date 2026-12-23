# Kuchie с поддержкой автоотметок

[Исходная версия Kuchie 2.6.0](https://github.com/kuchie-app/Kuchie/tree/3001f83da68bcf54a528e61f60a8fe93e069dc28) и [изменения для читалки](read.patch). Изменённые файлы Kuchie распространяются по [MPL 2.0](https://mozilla.org/MPL/2.0/).

Откройте [GitHub Actions](https://github.com/ApostolElite/mihon-exmanga/actions/workflows/kuchie.yml). В успешном запуске скачайте архив **Kuchie-ReManga-unsigned** в разделе **Artifacts**. Для скачивания войдите в GitHub. Файл Kuchie-ReManga.ipa нужно подписать перед установкой. Сохраните резервную копию библиотеки. При смене подписи iOS может создать для приложения отдельное хранилище.

Для сборки на Mac с Xcode, Flutter 3.50.3 и Java 21 выполните из корня репозитория расширения

```sh
git clone https://github.com/kuchie-app/Kuchie.git app
cd app
git checkout 3001f83da68bcf54a528e61f60a8fe93e069dc28
git apply ../kuchie/read.patch
tool/bootstrap
dart tool/check_remanga.dart
ios/MihonRuntime/prepare.sh
flutter build ios --release --no-codesign
tool/embed_entitlements
mkdir -p Payload
cp -R build/ios/iphoneos/Runner.app Payload/
zip -qry Kuchie-ReManga.ipa Payload
```

Расширение выдаёт одноразовый идентификатор только для страниц ReManga. Приложение хранит его вместе с конкретным набором страниц до завершения чтения. После сохранения прогресса оно возвращает идентификатор через локальный вызов расширения. Расширение проверяет сеанс и отправляет один ID через POST /api/activity/views/. В памяти остаётся не более 64 ожидающих отметок. Перезапуск среды расширений их сбрасывает.

Для проверки расширения выполните `python3 build.py`, затем `python3 test/kuchie.py` и `python3 test/kuchie_v18.py`. Тесты используют имитацию ответов сайта.
