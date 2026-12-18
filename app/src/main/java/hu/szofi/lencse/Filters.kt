package hu.szofi.lencse

/**
 * Filterek. A normál filterek egyetlen paraméteres GPU-függvényt hajtanak (Shaders.FILTERS / normalLook),
 * a trip filterek külön ágak ugyanott (tripLook). A „Natúr” semmit nem csinál: a kamera JPEG-je
 * érintetlenül mentődik, újratömörítés nélkül – ez a leggyorsabb és a legnyersebb.
 *
 * Referenciák: Portra 400 (lágy kontraszt, meleg bőr, pasztell csúcsfény), CineStill 800T (tungsten,
 * hideg árnyék, sárgás csúcsfény, piros halation), Classic Chrome, Velvia, Kodachrome, Tri-X.
 */
class Filter(
    val id: String,
    val title: String,
    val dot: Int,
    val trip: Int = -1,              // >= 0: trip filter sorszáma
    val amt: Float = 1f,             // 0 = Natúr (semmi)
    val sat: Float = 1f, val con: Float = 1f, val fade: Float = 0f,
    val sh: FloatArray = floatArrayOf(0f, 0f, 0f), val hi: FloatArray = floatArrayOf(0f, 0f, 0f),
    val vig: Float = 0f, val grain: Float = 0f,
    val wb: FloatArray = floatArrayOf(1f, 1f, 1f),
    val bw: FloatArray = floatArrayOf(0f, 0f, 0f),
    val hal: Float = 0f, val glow: Float = 0f,
) {
    val isNatural get() = trip < 0 && amt == 0f
    val animated get() = trip >= 0 || grain > 0f

    companion object {
        private fun f(vararg v: Float) = v

        val NORMAL = listOf(
            Filter("natur", "Natúr", 0xFFF4F1FF.toInt(), amt = 0f),
            Filter("claude", "Claude", 0xFFD97757.toInt(), sat = 1.06f, con = 1.08f, fade = 7f,
                sh = f(4f, -2f, 9f), hi = f(12f, 5f, -7f), vig = 0.20f, grain = 3.2f),
            Filter("portra", "Portra", 0xFFFFB38A.toInt(), sat = 0.9f, con = 0.94f, fade = 10f,
                sh = f(3f, 2f, 7f), hi = f(11f, 6f, -3f), wb = f(1.02f, 1f, 0.97f), grain = 2.5f),
            Filter("chrome", "Chrome", 0xFF9DB4C0.toInt(), sat = 0.74f, con = 1.16f, fade = 5f,
                sh = f(-3f, 2f, 7f), hi = f(7f, 4f, -2f), vig = 0.12f, grain = 2f),
            Filter("cine", "Cine 800T", 0xFFFF5A3D.toInt(), sat = 0.95f, con = 1.06f, fade = 6f,
                sh = f(-4f, 2f, 14f), hi = f(10f, 6f, -6f), wb = f(0.93f, 1f, 1.09f), hal = 1.6f, grain = 3.5f),
            Filter("velvia", "Velvia", 0xFF3DA5FF.toInt(), sat = 1.32f, con = 1.2f,
                sh = f(-2f, 0f, 6f), hi = f(4f, 2f, -4f), vig = 0.14f),
            Filter("kodachrome", "Kodachrome", 0xFFE8453C.toInt(), sat = 1.2f, con = 1.18f,
                sh = f(5f, 0f, -3f), hi = f(7f, 3f, -7f), wb = f(1.03f, 1f, 0.96f), vig = 0.16f, grain = 1.5f),
            Filter("polaroid", "Polaroid", 0xFFB8F2E6.toInt(), sat = 0.84f, con = 0.92f, fade = 24f,
                sh = f(-5f, 7f, 11f), hi = f(13f, 11f, -7f), vig = 0.32f, grain = 2.5f),
            Filter("y2k", "Y2K digi", 0xFFC6FF3D.toInt(), sat = 1.18f, con = 1.1f,
                sh = f(-3f, 0f, 9f), hi = f(-2f, 6f, 9f), wb = f(0.97f, 1f, 1.05f), glow = 0.35f),
            Filter("alom", "Álom", 0xFF8A5CFF.toInt(), sat = 1.08f, con = 1.0f, fade = 12f,
                sh = f(7f, -5f, 14f), hi = f(-3f, 5f, 5f), vig = 0.22f, glow = 0.45f, grain = 2f),
            Filter("trix", "Tri-X", 0xFFBDBDC8.toInt(), con = 1.35f, fade = 4f,
                bw = f(0.5f, 0.4f, 0.1f), vig = 0.22f, grain = 7f),
            Filter("noir", "Noir", 0xFF6E6E7E.toInt(), con = 1.45f, fade = 9f,
                bw = f(0.3f, 0.59f, 0.11f), vig = 0.38f, grain = 5.5f),
        )

        val TRIP = listOf(
            Filter("t_heat", "Hőkamera", 0xFFFF7A00.toInt(), trip = 0),
            Filter("t_aero", "Aerochrome", 0xFFFF2E88.toInt(), trip = 1),
            Filter("t_aura", "Aura", 0xFF3DF5FF.toInt(), trip = 2),
            Filter("t_liquid", "Folyékony", 0xFF8A5CFF.toInt(), trip = 3),
            Filter("t_kaleido", "Kaleidoszkóp", 0xFFFFE53D.toInt(), trip = 4),
            Filter("t_holo", "Holo", 0xFFB8C8FF.toInt(), trip = 5),
            Filter("t_solar", "Szolarizált", 0xFFFF3D9A.toInt(), trip = 6),
            Filter("t_fractal", "Fraktálbőr", 0xFFFF5A3D.toInt(), trip = 7),
            Filter("t_ghost", "Kromaszellem", 0xFF3D7BFF.toInt(), trip = 8),
            Filter("t_neg", "Negatív univerzum", 0xFF00FFC8.toInt(), trip = 9),
        )

        fun byId(id: String?) = (NORMAL + TRIP).firstOrNull { it.id == id }

        val SCENES = listOf("Spirál", "Julia-tánc", "Olvadás", "Kali-toll", "Aura-köd")
    }
}
