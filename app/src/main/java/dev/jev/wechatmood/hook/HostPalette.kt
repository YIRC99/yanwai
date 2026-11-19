package dev.jev.wechatmood.hook

/** Opaque module surfaces keep chat wallpapers from affecting text contrast. */
internal data class HostPalette(
    val surface: Int, val card: Int, val ink: Int, val muted: Int, val border: Int,
    val accent: Int, val onAccent: Int, val soft: Int, val apricot: Int, val warmInk: Int, val error: Int,
) {
    companion object {
        val light = HostPalette(
            surface = 0xfffaf8f4.toInt(), card = 0xfffffcf8.toInt(), ink = 0xff252838.toInt(),
            muted = 0xff666473.toInt(), border = 0xffded9d3.toInt(), accent = 0xff484e95.toInt(),
            onAccent = 0xffffffff.toInt(), soft = 0xffeaebfb.toInt(), apricot = 0xfffae9da.toInt(),
            warmInk = 0xff874c30.toInt(), error = 0xff963a41.toInt(),
        )
        val night = HostPalette(
            surface = 0xff22232d.toInt(), card = 0xff292a34.toInt(), ink = 0xfff6f2ec.toInt(),
            muted = 0xffc1bdc9.toInt(), border = 0xff51505c.toInt(), accent = 0xffbfc3ff.toInt(),
            onAccent = 0xff25294e.toInt(), soft = 0xff383b54.toInt(), apricot = 0xff48362f.toInt(),
            warmInk = 0xfff5c09e.toInt(), error = 0xffffb6bb.toInt(),
        )
    }
}
