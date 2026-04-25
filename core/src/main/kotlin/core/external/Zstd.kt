package core.external

import org.khronos.webgl.Uint8Array

@JsModule("fzstd")
@JsNonModule
external object Zstd {
    fun decompress(data: Uint8Array): Uint8Array

    fun compress(data: Uint8Array): Uint8Array
}
