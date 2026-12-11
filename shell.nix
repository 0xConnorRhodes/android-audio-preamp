# Build shell for this repo: JDK 17 + a composed Android SDK
# (platform 35, build-tools 35.0.0), matching what the app builds
# against. Usage:
#
#   nix-shell --run './gradlew :app:assembleDebug'
#   nix-shell --run './gradlew :app:testDebugUnitTest'
#
# APK out: app/build/outputs/apk/debug/app-debug.apk
let
  nixpkgs = builtins.fetchTarball {
    url = "https://github.com/NixOS/nixpkgs/archive/b1b875982b17dabde9b4a37f3e229e74913e6db3.tar.gz";
  };
  pkgs = import nixpkgs {
    system = "x86_64-linux";
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
  };
  androidComposition = pkgs.androidenv.composeAndroidPackages {
    platformToolsVersion = "36.0.0";
    buildToolsVersions = [ "35.0.0" ];
    platformVersions = [ "35" ];
    includeEmulator = false;
    includeSystemImages = false;
    includeSources = false;
    includeNDK = false;
  };
in
pkgs.mkShell {
  buildInputs = [
    pkgs.temurin-bin-17
    pkgs.gradle
    pkgs.kotlin
    androidComposition.androidsdk
  ];
  JAVA_HOME = "${pkgs.temurin-bin-17}";
  ANDROID_HOME = "${androidComposition.androidsdk}/libexec/android-sdk";
  ANDROID_SDK_ROOT = "${androidComposition.androidsdk}/libexec/android-sdk";
}
