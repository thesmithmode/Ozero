[Русский](README.md) | [English](README.en.md) | Español | [Português](README.pt.md)

# Ozero

[![CI](https://github.com/thesmithmode/Ozero/actions/workflows/ci.yml/badge.svg?branch=dev)](https://github.com/thesmithmode/Ozero/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/thesmithmode/Ozero?include_prereleases&sort=semver)](https://github.com/thesmithmode/Ozero/releases)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

Cliente VPN open-source para Android con soporte para múltiples motores de transporte y ofuscación de tráfico bajo una interfaz unificada.

## Vista previa experimental para escritorio

La rama experimental `PC` contiene una interfaz Compose Desktop preliminar. El workflow de escritorio está configurado para compilar paquetes `.exe` para Windows x64 y `.deb` para Debian/Linux x64 como artefactos de GitHub Actions. La interfaz sigue en fase de preview; aún no se han verificado la conexión VPN ni el enrutamiento del tráfico de todo el sistema. Estos paquetes todavía no son un cliente VPN de escritorio listo para usar.

## Requisitos

- Android 7.0+ (API 24); se recomienda Android 10+
- ABI: `arm64-v8a`

## Motores soportados

| Motor | Transporte | Propósito |
|-------|------------|-----------|
| ByeDPI | proxy TCP local | Fragmentación SNI, ofuscación del handshake TLS |
| WARP (AmneziaWG) | WireGuard/UDP | Cloudflare WARP con campos extendidos junk/S1-S2/H1-H4 |
| FPTN | HTTPS + SNI Reality | Ofuscación del handshake TLS imitando dominios populares |
| URnetwork | mesh P2P | Anonimización mediante una red peer de proveedores |
| MasterDNS | DNS sobre UDP | Fallback de emergencia, desplegado en tu propio VPS en un clic |
| sing-box | protocolos y transportes de libbox | Perfiles, suscripciones, selección automática y cadenas |
| Opera Proxy | SOCKS5 TCP | Selección de región y servidor; VPN o proxy |
| WARP 2 (MASQUE) | CONNECT-IP / HTTP/3 o HTTP/2 | Perfil WARP independiente con fallback automático |
| Telegram WSS | TLS WebSocket + WARP | Tráfico de los DC de Telegram por WSS y el resto por WARP |
| gfVPN | VPN / TCP | Selección manual del modo, región y transporte |

Cada motor está aislado en un módulo Gradle dedicado y se conecta mediante la interfaz `EnginePlugin`.

## Arquitectura

- Arquitectura modular: cada transporte es un módulo Gradle dedicado `engine-*`
- Interfaz `EnginePlugin` unificada — la aplicación no depende de los detalles del transporte
- Sistema de plugins extensible
- Kill-switch configurable en modo VPN: bloquea el tráfico ante un fallo según la política de enrutamiento.
- URnetwork también puede actuar como relay en segundo plano junto a otro motor conectado; el funcionamiento y las recompensas dependen de la configuración y del servicio.
- Las versiones se instalan manualmente; la aplicación no incluye un actualizador de APK integrado.
- Compilación reforzada: R8 minify + shrink, ofuscación de clases
- UI por motor con sus propios ajustes

## Compilación

```bash
git clone --branch dev https://github.com/thesmithmode/Ozero.git
cd Ozero
```

Antes de compilar, prepara las bibliotecas nativas y los artefactos de los SDK. La compilación de release también requiere variables de firma del APK y una clave pública de actualizaciones. Consulta la [guía de compilación](docs/build.md) (en ruso); clonar el repositorio no prepara todos los motores.

## Documentación

- [Arquitectura y ciclo de vida](docs/architecture.md) (en ruso)
- [Compilación y publicación de APK](docs/build.md) (en ruso)
- Motores: [WARP](engine-warp/README.md), [URnetwork](engine-urnetwork/README.md), [FPTN](engine-fptn/README.md), [Opera Proxy](engine-opera/README.md), [WARP 2 (MASQUE)](engine-masque/README.md), [Telegram WSS](engine-tgwss/README.md), [gfVPN](engine-gfvpn/README.md)

El desarrollo se integra en `dev`, aunque la rama predeterminada de GitHub es `main`. Un push a `main` inicia la publicación de un APK.

## Licencia

GPLv3 — ver [LICENSE](LICENSE).
