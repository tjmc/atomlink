{
  description = "atomlink_android — Potensic Atom 2 AoA bridge APK";

  inputs = {
    nixpkgs.url = "github:nixos/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachDefaultSystem (system:
      let
        # The Android SDK packages are marked unfree, so we need an overlay
        # instance that allows them.
        pkgs = import nixpkgs {
          inherit system;
          config.allowUnfree = true;
          config.android_sdk.accept_license = true;
        };

        # Pinned Android SDK: compileSdk/targetSdk = 34, build-tools 34.0.0.
        # composeAndroidPackages returns { androidsdk, ... }; the actual SDK
        # tree lives under androidsdk/libexec/android-sdk.
        androidComposition = pkgs.androidenv.composeAndroidPackages {
          platformVersions = [ "34" ];
          # AGP 8.13 defaults to build-tools 35.0.0; 34.0.0 is also present
          # to match compileSdk 34 if you pin it explicitly.
          buildToolsVersions = [ "34.0.0" "35.0.0" ];
          includeEmulator = false;
          includeNDK = false;
          includeSources = false;
          includeSystemImages = false;
        };

        androidSdk = androidComposition.androidsdk;
        androidHome = "${androidSdk}/libexec/android-sdk";

        jdk = pkgs.jdk17;
      in
      {
        devShells.default = pkgs.mkShell {
          packages = [
            jdk
            androidSdk
            pkgs.android-tools # adb, fastboot
          ];

          env = {
            JAVA_HOME = "${jdk}";
            ANDROID_HOME = androidHome;
            ANDROID_SDK_ROOT = androidHome;
            GRADLE_OPTS = "-Dorg.gradle.daemon=false -Dfile.encoding=UTF-8";
          };

          shellHook = ''
            echo "atomlink_android dev shell"
            echo "  JDK:           $(java -version 2>&1 | head -1)"
            echo "  ANDROID_HOME:  $ANDROID_HOME"
            echo ""
            echo "Build the distributable APK (auto-signed debug, installable by sideload):"
            echo "  ./gradlew assembleDebug"
            echo "  -> app/build/outputs/apk/debug/app-debug.apk"
            echo ""
            echo "Build an unsigned release APK (needs your own signing before install):"
            echo "  ./gradlew assembleRelease"
            echo "  -> app/build/outputs/apk/release/app-release-unsigned.apk"
            echo ""
            echo "Run unit tests:"
            echo "  ./gradlew testDebugUnitTest"
          '';
        };
      }
    );
}
