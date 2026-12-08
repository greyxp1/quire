{
  description = "A fast, minimal Android EPUB reader";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = {nixpkgs, ...}: let
    system = "x86_64-linux";
    pkgs = import nixpkgs {
      inherit system;
      config = {
        allowUnfree = true;
        android_sdk.accept_license = true;
      };
    };
    buildTools = "36.0.0";
    android = pkgs.androidenv.composeAndroidPackages {
      platformVersions = ["37.2"];
      buildToolsVersions = [buildTools];
      includeCmake = false;
    };
    sdk = "${android.androidsdk}/libexec/android-sdk";
  in {
    packages.${system} = {
      # Regenerate app/src/main/assets/dictionary.db from this output after changing the builder.
      dictionary = pkgs.runCommand "dictionary.db" {nativeBuildInputs = [pkgs.python3];} ''
        python3 ${./tools/build_dictionary.py} ${pkgs.wordnet}/dict $out
      '';

      # Copy into app/src/main/res/font after updating nixpkgs.
      fonts = pkgs.runCommand "fonts" {} ''
        mkdir $out
        cd ${pkgs.crimson-pro}/share/fonts/truetype
        cp CrimsonPro-Regular.ttf $out/crimson_pro_regular.ttf
        cp CrimsonPro-Italic.ttf $out/crimson_pro_italic.ttf
        cp CrimsonPro-Bold.ttf $out/crimson_pro_bold.ttf
        cp CrimsonPro-BoldItalic.ttf $out/crimson_pro_bold_italic.ttf
      '';
    };

    devShells.${system}.default = pkgs.mkShell {
      packages = [pkgs.jdk21 android.androidsdk];
      ANDROID_HOME = sdk;
      JAVA_HOME = pkgs.jdk21.home;
      GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/${buildTools}/aapt2";
    };
  };
}
