Vendored jars — vendored so the build is self-contained and reproducible without
fetching from mavenCentral at build time (and to pin exact versions). The build box
is online; re-fetch from Maven Central if versions change. Source: local Cameo
install (MSOSA2026xRef1).
- groovy-5.0.0.jar  (Apache-2.0)  from plugins/com.nomagic.magicdraw.automaton/lib/
- jackson-databind/core/annotations (Apache-2.0) from lib/
Groovy 5.0.0 verified to parseClass+invoke on JDK 21 and 27 with no --add-opens.
Runtime requires JDK 17+.
