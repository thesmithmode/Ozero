#pragma once

namespace fptn::protocol::https {
enum class CensorshipStrategy {
  kSni = 0, kTlsObfuscator = 1, kSniRealityMode = 2,
  kSniRealityModeChrome145 = 20, kSniRealityModeChrome146, kSniRealityModeChrome147,
  kSniRealityModeChrome148, kSniRealityModeChrome149,
  kSniRealityModeFirefox149 = 60, kSniRealityModeFirefox150, kSniRealityModeFirefox151,
  kSniRealityModeYandex24 = 80, kSniRealityModeYandex25, kSniRealityModeYandex26_3,
  kSniRealityModeYandex26_4, kSniRealityModeSafari26_4 = 100, kSniRealityModeSafari26_5,
};
}
