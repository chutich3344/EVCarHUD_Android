// Giả lập tình huống giao thông trên máy tính, chạy đúng Hud.kt / Tracker.kt / Motion.kt của app (phần vẽ Android thay bằng vỏ rỗng ở stub/).
//   cd tools/gia-lap && gradle run --args="0 5000 loi.txt"      (từ số thứ tự 0, 5000 tình huống, ghi ca lỗi ra loi.txt)
plugins { kotlin("jvm") version "2.2.10"; application }
repositories { mavenCentral() }
kotlin {
    jvmToolchain(21)
    sourceSets["main"].kotlin.setSrcDirs(listOf("src", "stub", "../../app/src/main/java/com/kevin/evcarhud"))
    sourceSets["main"].kotlin.include("*.kt")
    sourceSets["main"].kotlin.exclude { e -> e.file.parentFile.name == "evcarhud" && e.file.name !in setOf("Hud.kt", "Tracker.kt", "Motion.kt") }
}
application { mainClass.set("MainKt") }
