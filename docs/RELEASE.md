# Release optimization

The release variant enables R8 full mode, bytecode shrinking, obfuscation, and optimized resource shrinking.
The debug variant retains its existing configuration.

## Build

```sh
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

Use the existing release credentials through `keystore.properties` or the environment variables documented in `keystore.properties.example`.
The optimization change leaves signing, application ID, version name, version code, and ABI splits under the existing release process.

## Native code and logs

The Root TUN C++ library uses `-O3`, Thin LTO, hidden symbol visibility, section collection, and safe identical-code folding.
These flags apply to `Release` and `RelWithDebInfo`, which AGP uses for the release variant.
AGP strips native debug symbols from APKs and retains separate native symbol files.
The bundled Rust network library stays unchanged.

Release builds remove Android verbose, debug, and info log calls while retaining warnings and errors.
Root TUN native debug and info logs are disabled when `NDEBUG` is set.

## Runtime entry points

The keep rules preserve JNI class and method names and the Root service entry points used by libsu's separate loader.
Other code remains eligible for shrinking, obfuscation, and optimization.
Dependency keep rules remain enabled.

Keep the matching `app/build/outputs/mapping/release/mapping.txt` to decode obfuscated stack traces.
After changing optimization settings, test Root service startup and the VPN transport on a device.

## UI responsiveness

The coordinator dispatches start, stop, and session adoption to `Dispatchers.IO` before acquiring its lifecycle mutex.
Its polling scope alone does not move work out of a caller's `viewModelScope` coroutine.
VPN consent switches back to `Dispatchers.Main.immediate`; libsu binding keeps its existing main-thread dispatch.
Save validation also runs on IO because it invokes the native parser. Results are discarded if the draft or global settings changed during validation.
TOML imports and profile/settings JSON decoding run on `Dispatchers.Default`.
Profile selection changes do not re-decode unchanged profile JSON.

For performance comparisons, use the same device, data, and compilation state with an optimized release build, without an attached debugger.
Debug-build ART verification/JIT pauses and emulator system contention are not reliable release-performance measurements.
Check cold startup, opening Profiles and its add menu, importing TOML, saving a profile, and connecting/disconnecting separately.
Verify that VPN consent still opens and cancellation/denial leaves no active VPN; test root adoption and disconnect on a rooted device.
Keep frame timings and a system trace when measuring an improvement; logcat's skipped-frame messages alone cannot attribute the time to a specific method.
