package dev.jev.wechatmood.hook

/** Opaque module surfaces keep chat wallpapers from affecting text contrast. */
internal data class HostPalette(
    val surface: Int, val card: Int, val ink: Int, val muted: Int, val border: Int,
    val accent: Int, val onAccent: Int, val soft: Int, val replySurface: Int, val warmInk: Int, val error: Int,
) {
    companion object {
        val light = HostPalette(
            surface = 0xfffafaf6.toInt(), card = 0xfffffffc.toInt(), ink = 0xff202c28.toInt(),
            muted = 0xff54615a.toInt(), border = 0xffd8ded5.toInt(), accent = 0xff235a49.toInt(),
            onAccent = 0xfffffffc.toInt(), soft = 0xffdfede5.toInt(), replySurface = 0xfff0ecd9.toInt(),
            warmInk = 0xff62603a.toInt(), error = 0xff983f44.toInt(),
        )
        val night = HostPalette(
            surface = 0xff18221e.toInt(), card = 0xff222e28.toInt(), ink = 0xffe9f0e8.toInt(),
            muted = 0xffbac7bc.toInt(), border = 0xff49574e.toInt(), accent = 0xffa8d9c2.toInt(),
            onAccent = 0xff16382b.toInt(), soft = 0xff30473b.toInt(), replySurface = 0xff403f30.toInt(),
            warmInk = 0xffded9a9.toInt(), error = 0xffffb9b8.toInt(),
        )
    }
}
