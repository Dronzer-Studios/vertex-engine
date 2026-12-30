<p align="center"><img src="docs/banner.svg" alt="Vertex Engine: Folia, with places to plug in native modules" width="100%"></p>

<p align="center">
  <a href="LICENSE"><img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-8fa3ff"></a>
  <img alt="Minecraft 26.2" src="https://img.shields.io/badge/Minecraft-26.2-5fb59b">
  <img alt="Java 25" src="https://img.shields.io/badge/Java-25-ffcf5c">
  <a href="https://github.com/Dronzer-Studios/vertex-engine/actions/workflows/build.yml"><img alt="Build" src="https://github.com/Dronzer-Studios/vertex-engine/actions/workflows/build.yml/badge.svg"></a>
</p>

Vertex Engine is a [Folia](https://github.com/PaperMC/Folia) server that lets modules take over the heavy
parts: generating terrain, lighting chunks, storing the world, finding paths for mobs and keeping crowded
regions fast. A module is one jar in a folder. Take
it out, and the server goes back to doing that job itself.

Plugins made for Folia work as usual.

## Modules

| Module | What it takes over |
|---|---|
| [Oxide](https://github.com/Dronzer-Studios/oxide) | terrain and light, in Rust |
| Neutron | world storage, in about half the space |
| Proton | pathfinding for walking mobs, in Rust |
| Boron | saving time on entities when a region falls behind |
| Overforge | nothing: it draws a web map of the server's worlds |

## Getting started

```bash
git clone https://github.com/Dronzer-Studios/vertex-engine.git
cd vertex-engine
./gradlew applyAllPatches
./gradlew :folia-server:createPaperclipJar
```

You need JDK 25 and Git. The server jar appears in `folia-server/build/libs/`. Start it with native
access, which modules written in Rust need:

```bash
java -Xms12G -Xmx12G --enable-native-access=ALL-UNNAMED -jar server.jar --nogui
```

Then put modules in `vertex/modules/` and restart. Each keeps its settings in `vertex/<module>/`.

## How it works

```mermaid
flowchart TB
    subgraph server[Folia]
        gen[Chunk generation]
        light[Light engine]
        store[Region files]
        paths[Mob pathfinding]
        mobs[Entity ticking]
    end
    gen <--> hook1[ChunkGenerationHook]
    light <--> hook2[ChunkLighter]
    store <--> hook3[RegionStore]
    paths <--> hook4[PathSearch]
    mobs <--> hook5[EntityLimits]
    hook1 <--> oxide[Oxide]
    hook2 <--> oxide
    hook3 <--> neutron[Neutron]
    hook4 <--> proton[Proton]
    hook5 <--> boron[Boron]
```

- **Falling back:** when a module is missing, fails or turns a chunk down, the server generates or
  lights that chunk itself.
- **Storage is the exception:** if a world was stored by a module that is no longer installed, the
  server refuses to start. It would find no chunks and generate everything again.
- **Cheaper saving:** chunks take less work to save, with or without modules.
- **Always-on profiler:** shows where tick and generation time goes, without another plugin.

## Writing a module

Implement `VertexModule`, name your class in
`META-INF/services/dev.vertex.engine.api.VertexModule`, and register what you take over:

```java
public final class MyModule implements VertexModule {
    @Override public String id() { return "mymodule"; }
    @Override public String version() { return "1.0"; }

    @Override
    public void onEnable(ModuleContext context) {
        context.registerChunkGeneration(new MyGenerator(), Set.of(ChunkStage.NOISE));
    }
}
```

| Hook | Takes over |
|---|---|
| `ChunkGenerationHook` | terrain, and any later stages you name |
| `ChunkLighter` | the light of new chunks |
| `RegionStore` | where region data is kept |
| `PathSearch` | finding paths for walking mobs |
| `EntityLimits` | how often mobs act, and how far items merge, in slow regions |

The API has no Minecraft types in it. It is on GitHub Packages as `dev.vertex:vertex-engine-api`, or
install it locally with `./gradlew :vertex-engine-api:publishToMavenLocal`. It is still changing, so
expect to update modules along with the server.

## License

[GPL-3.0](LICENSE), built on [Folia](https://github.com/PaperMC/Folia) and
[Paper](https://github.com/PaperMC/Paper). Made by Dronzer Studios. Not affiliated with Mojang or
Microsoft.
