# Third-party notices

## ByeByeDPI v1.7.5 (GPL-3.0)

Asset files copied verbatim from [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI) v1.7.5 under GPL-3.0:

- `engine-byedpi/src/main/assets/byedpi_strategies.list` — source: `app/src/main/assets/proxytest_strategies.list`
- `engine-byedpi/src/main/assets/byedpi_test_sites.list` — source: `app/src/main/assets/proxytest_general.sites`
- `app/src/main/assets/proxytest_strategies.list` — verbatim copy (74 strategies, F1 auto-test screen)
- `app/src/main/assets/proxytest_general.sites` — verbatim copy
- `app/src/main/assets/proxytest_youtube.sites` — verbatim copy
- `app/src/main/assets/proxytest_telegram.sites` — verbatim copy
- `app/src/main/assets/proxytest_discord.sites` — verbatim copy
- `app/src/main/assets/proxytest_cloudflare.sites` — verbatim copy
- `app/src/main/assets/proxytest_googlevideo.sites` — verbatim copy
- `app/src/main/assets/proxytest_social.sites` — verbatim copy

Ozero is also licensed GPL-3.0 — compatible. ByeByeDPI authorship preserved via source attribution.

## ByeDPI (hufrea/byedpi)

Native library `libbyedpi.so` built from [hufrea/byedpi](https://github.com/hufrea/byedpi) under MIT.

## hev-socks5-tunnel

Native library `libhev-socks5-tunnel.so` from [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) under MIT.

## Routing rule-sets (desktop)

- Binary sing-box rule-sets in `/usr/lib/ozero/rulesets` on Linux and the Windows application bundle (list: `desktop/rulesets/bundled.txt`) are downloaded unmodified from [runetfreedom/russia-v2ray-rules-dat](https://github.com/runetfreedom/russia-v2ray-rules-dat) (`release` branch) under GPL-3.0. Their upstream sources include [v2fly/domain-list-community](https://github.com/v2fly/domain-list-community) (MIT), antifilter.download / community.antifilter.download and re:filter lists; attribution is kept through these source links. The desktop app refreshes the same files daily into the user state directory.
- Country GeoIP rule-sets are bundled in `desktop/rulesets/vendor/region-rule-sets.zip` from [Loyalsoldier/geoip](https://github.com/Loyalsoldier/geoip) commit `59a496cc9dccc27246a0642106218d0defd6a7fe` (`srs/<ISO-3166-1-alpha-2-lowercase>.srs`). The archive manifest records source blob IDs, paths and SHA-256 values. The upstream documents CC-BY-SA-4.0 and GPL-3.0 for its sing-box SRS data. This product includes GeoLite2 data created by MaxMind, available from https://www.maxmind.com.
- China and Iran GeoSite rule-sets are bundled from [MetaCubeX/meta-rules-dat](https://github.com/MetaCubeX/meta-rules-dat) commit `96515f9ae379c7d22e6a0c6d09ce1c744dc73968` (`geo/geosite/cn.srs` and `geo/geosite/category-ir.srs`). The project is GPL-3.0. The archive manifest records source blob IDs, paths and SHA-256 values.
- Optional malware/phishing/cryptominer lists are downloaded on demand (not packaged) from [KaringX/karing-ruleset](https://github.com/KaringX/karing-ruleset) (`sing` branch, `geo/`). The repository declares no license file; the lists are treated as CC BY-SA 4.0-style community data with attribution and are not redistributed in the package.
- The «Россия» routing preset follows the group logic of Karing's `assets/datas/preset/ru.json` ([KaringX/karing](https://github.com/KaringX/karing)); no Karing code or data files are copied.
