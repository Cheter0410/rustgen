# Rustgen

[![Modrinth](https://img.shields.io/modrinth/dt/rustgen?color=00AF5C&label=Modrinth&logo=modrinth)](https://modrinth.com/mod/rustgen)
[![GitHub](https://img.shields.io/badge/GitHub-repo-181717?logo=github)](https://github.com/cheter0410/rustgen)
[![GitHub Release](https://img.shields.io/github/v/release/cheter0410/rustgen)](https://github.com/cheter0410/rustgen/releases)
[![GitHub Issues](https://img.shields.io/github/issues/cheter0410/rustgen)](https://github.com/cheter0410/rustgen/issues)
[![License](https://img.shields.io/github/license/cheter0410/rustgen)](https://github.com/cheter0410/rustgen/blob/main/LICENSE)

A Minecraft Fabric mod that speeds up world generation by moving its most expensive steps to native code written in Rust. Generated chunks are bit-identical to vanilla.

## Requirements

- Minecraft 26.3
- Fabric Loader 0.20.1 or newer
- Java 25 or newer
- Windows or Linux, x86_64

Fabric API is not required. On unsupported platforms world generation stays vanilla.

## Features

Native implementations of terrain noise and density functions, aquifers, chunk filling, surface rules, biome lookup, ore placement, sculk patches and structure terrain adaptation. Initial chunk lighting is native when ScalableLux is installed.

Chunky pregeneration, default seed, server with C2ME (12 threads), Lithium, ScalableLux and FerriteCore:

| Dimension | i9-11900KF | Ryzen 5 5600G |
|---|---|---|
| Overworld | 299 → 583 chunks/s (+95 %) | 408 → 628 chunks/s (+54 %) |
| Nether | 556 → 959 chunks/s (+72 %) | 761 → 1034 chunks/s (+36 %) |
| End | no change | no change |

<details>
<summary><b>Technical Details</b></summary>

### Parity

Native paths use the same floating point precision, order of operations and random number sequence as vanilla. SIMD paths (AVX2, AVX-512) are selected at runtime and produce the same results as the scalar code. Density functions, surface rules and features added by datapacks or other mods are left to vanilla.

### Options

- `-Drustgen.mode=off` disables the mod. No vanilla code is changed.
- `-Drustgen.mode=verify` compares every native result with vanilla and logs differences.
- `-Drustgen.profile=full` additionally covers carvers, structure placement and more features. No measurable gain in the benchmark above.

</details>

## Installation

1. Download the jar from [Modrinth](https://modrinth.com/mod/rustgen) or the [GitHub Releases page](https://github.com/cheter0410/rustgen/releases)
2. Place it in your `mods` folder.
3. Launch the game normally.

## Compatibility

Works on dedicated servers and in singleplayer. Tested with Fabric API, Chunky, C2ME, Lithium, ScalableLux, FerriteCore, ModernFix, Krypton, VMP, ServerCore, Terralith and Tectonic. Mods that replace vanilla world generation code may conflict with it; please open an issue with your log.

## Building

Requires JDK 25, Rust and MinGW-w64 with the `x86_64-pc-windows-gnu` target.

```
./gradlew build
```

The jar is written to `build/libs/`. `-PskipWindows` builds the Linux library only.

Client game test (singleplayer world generation):

```
./gradlew runClientGameTest
```

## License

Licensed under LGPL-3.0-only. See [LICENSE](https://github.com/cheter0410/rustgen/blob/main/LICENSE) for details.

## Contributing

Issues and pull requests are welcome.
