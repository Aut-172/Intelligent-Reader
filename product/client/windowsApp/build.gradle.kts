plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(21) }

kotlin.sourceSets.named("test") {
    kotlin.srcDir(rootProject.file("test-fixtures/kotlin"))
}

dependencies {
    implementation(project(":shared"))
    implementation("org.xerial:sqlite-jdbc:3.49.1.0")
    implementation("org.apache.pdfbox:pdfbox:3.0.5")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.19.4")
    implementation("com.microsoft.onnxruntime:onnxruntime:1.18.0")
    implementation("ai.djl.huggingface:tokenizers:0.35.0")
    testImplementation(kotlin("test-junit"))
}

application { mainClass.set("reader.windows.ReaderCliKt") }

tasks.named<JavaExec>("run") { standardInput = System.`in` }
