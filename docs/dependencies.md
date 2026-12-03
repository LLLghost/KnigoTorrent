# Лицензии зависимостей

[MIT](../LICENSE) относится к собственному коду Книготора. Лицензии
сторонних компонентов сохраняются. APK, тестовые зависимости и инструменты
сборки имеют разные наборы компонентов.

## В каждом APK

| Компонент | Откуда и под какой лицензией |
| --- | --- |
| Java API и JNI-обёртка jlibtorrent 2.0.12.9 | [FrostWire, MIT](https://github.com/frostwire/frostwire-jlibtorrent/blob/e71a7ee23cb22f8e1db23b3e49108d3de8097710/LICENSE.md). Java JAR и два Android JAR для arm64-v8a и x86_64. |
| Нативный libtorrent | [BSD-3-Clause, коммит cb6fe6b9c](https://github.com/arvidn/libtorrent/blob/cb6fe6b9c28735b42edd77740a554d1709acad02/COPYING). Статически подключён к JNI-библиотеке по [рецепту FrostWire](https://github.com/frostwire/frostwire-jlibtorrent/blob/e71a7ee23cb22f8e1db23b3e49108d3de8097710/swig/Jamfile). |
| Boost 1.88.0 и OpenSSL 3.6.0 | [BSL-1.0](https://www.boost.org/LICENSE_1_0.txt) и [Apache-2.0](https://github.com/openssl/openssl/blob/openssl-3.6.0/LICENSE.txt); версии заданы в [рецепте FrostWire](https://github.com/frostwire/frostwire-jlibtorrent/blob/e71a7ee23cb22f8e1db23b3e49108d3de8097710/swig/build-utils.shinc). |
| Нативная среда C++ (Android NDK) | Android-конфигурации JNI [arm64](https://github.com/frostwire/frostwire-jlibtorrent/blob/e71a7ee23cb22f8e1db23b3e49108d3de8097710/swig/config/android-arm64-config.jam) и [x86_64](https://github.com/frostwire/frostwire-jlibtorrent/blob/e71a7ee23cb22f8e1db23b3e49108d3de8097710/swig/config/android-x86_64-config.jam) задают статическое подключение стандартной библиотеки. В уведомлениях сохранены тексты лицензий [libc++](https://github.com/llvm/llvm-project/blob/llvmorg-19.1.0/libcxx/LICENSE.TXT) и [compiler-rt](https://github.com/llvm/llvm-project/blob/llvmorg-19.1.0/compiler-rt/LICENSE.TXT), Apache-2.0 с исключениями LLVM и историческими уведомлениями. |

Разрешения и уведомления включены в [основной файл уведомлений](../app/src/main/assets/THIRD_PARTY_NOTICES) и [приложения к нему](../app/src/main/assets/licenses/),
поставляемые в APK. Там же находится текст MIT для Книготора. Android SDK
используется при сборке, а системные
библиотеки самого Android поставляются ОС, а не Книготором.

## Только в варианте `rar`

- [Junrar 7.6.0](https://github.com/junrar/junrar/blob/v7.6.0/LICENSE), UnRAR.
  Лицензия допускает чтение RAR, но ограничивает использование кода для
  воссоздания алгоритма сжатия. Поэтому она не приравнивается к MIT или иной
  лицензии с неограниченными областями применения.
- [SLF4J API 2.0.17](https://central.sonatype.com/artifact/org.slf4j/slf4j-api/2.0.17),
  MIT: транзитивная runtime-зависимость [Junrar](https://central.sonatype.com/artifact/com.github.junrar/junrar/7.6.0).

Уведомления обоих компонентов находятся в
[THIRD_PARTY_NOTICES_RAR](../app/src/rar/assets/THIRD_PARTY_NOTICES_RAR).
Вариант `openSource` не включает ни библиотеку Junrar, ни это уведомление.
Он сохраняет ZIP/ZIP64, ISO и OPDS, но не распаковывает RAR.

## Сборка и тесты

Gradle Wrapper распространяется в исходном репозитории и не входит в APK.
[Копия Apache-2.0 из JAR](../gradle/wrapper/LICENSE-Gradle-Wrapper.txt)
оставлена рядом с Wrapper. Gradle 8.9, Android Gradle Plugin 8.7.3, их
транзитивные зависимости, JUnit 4.13.2 и Robolectric 4.14.1 (с их
зависимостями) нужны для сборки или тестов и не заявлены как компоненты APK.

## Проверка происхождения

Версии заданы в Gradle. [Релиз FrostWire 2.0.12.9](https://github.com/frostwire/frostwire-jlibtorrent/releases/expanded_assets/release%2F2.0.12.9)
публикует следующие SHA-256 для своих JAR:

| JAR | SHA-256 |
| --- | --- |
| `jlibtorrent-2.0.12.9.jar` | `c96316e640397249ecfbbe56c355afef472190b8d47d51a94a03e47eb60c219a` |
| `jlibtorrent-android-arm64-2.0.12.9.jar` | `8e48600b74a9f497ce2c7e1e6a025ce550f039658baef986ad634298758d5b9d` |
| `jlibtorrent-android-x86_64-2.0.12.9.jar` | `79e933f021f3cf94953d7b33cd37fe212412367b4d87780a601483530e7b1680` |

Это контрольные суммы артефактов релиза, не утверждение о побитовой
воспроизводимости сторонних JNI-бинарников. При обновлении зависимостей
проверь оба графа:

```sh
./gradlew :app:dependencies --configuration openSourceDebugRuntimeClasspath
./gradlew :app:dependencies --configuration rarDebugRuntimeClasspath
```

Сверь отпечатки платформенных JAR и обнови уведомления до публикации APK.
