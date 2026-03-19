# tunnel-sdk

An Android library for creating Cloudflare Tunnels on Android devices. It wraps the `cloudflared` binary and exposes a simple Kotlin API to expose local ports via secure public URLs.

## Installation

Add JitPack to your root `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Add the dependency to your `app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.hanxi:tunnel-sdk:1.0.0")
}
```

## Setup

Before using the SDK, download the `cloudflared` binaries for each ABI:

```bash
./download_cloudflared.sh
```

This places the binaries under `src/main/jniLibs/` as `libcloudflared.so` so Android can package and extract them at install time.

## Usage

### Coroutine API (suspend)

```kotlin
import com.droidrun.tunnel.TunnelSDK

// Start a tunnel for a single port
val url: String = TunnelSDK.start(context, port = 8080)

// Start tunnels for multiple ports
val urls: Map<Int, String> = TunnelSDK.startMultiple(context, ports = listOf(8080, 8081))

// Stop all tunnels
TunnelSDK.stop(context)
```

### Callback API (non-suspend)

```kotlin
TunnelSDK.startMultipleAsync(
    context = context,
    ports = listOf(8080, 8081),
    onSuccess = { urls ->
        val httpUrl = urls[8080]
        val wsUrl = urls[8081]
    },
    onError = { error ->
        Log.e("MyApp", "Tunnel failed: $error")
    }
)
```

### State Listener

```kotlin
TunnelSDK.addStateListener(object : TunnelStateListener {
    override fun onStateChanged(port: Int, state: TunnelState) {}
    override fun onUrlResolved(port: Int, url: String) {}
    override fun onError(port: Int, error: String) {}
})
```

## Requirements

- Android API 30+
- Kotlin 1.9+

## License

[MIT](LICENSE)
