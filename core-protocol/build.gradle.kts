plugins { base }

// Publish the gomobile AAR directly. A nested AAR inside an Android library loses JNI files.
val nativeAar by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}
val archive = layout.buildDirectory.file("native/bridge.aar")
val bindGo by tasks.registering(Exec::class) {
    inputs.files(fileTree(".") { include("**/*.go", "go.mod", "go.sum", "bind.sh") })
    outputs.file(archive)
    commandLine("bash", "bind.sh")
}
artifacts.add(nativeAar.name, archive) { builtBy(bindGo) }
tasks.assemble { dependsOn(bindGo) }
