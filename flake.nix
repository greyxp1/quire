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
      dictionary = pkgs.runCommand "dictionary.db" {nativeBuildInputs = [pkgs.kotlin pkgs.sqlite];} ''
        HOME=$TMPDIR kotlin ${./tools/dictionary.main.kts} ${pkgs.wordnet}/dict | sqlite3 -bail $out
      '';

      # Copy into app/src/main/res/font after updating nixpkgs or Libron.
      fonts = let
        libron = pkgs.fetchzip {
          url = "https://github.com/nicoverbruggen/libron/releases/download/v0.33/Libron.zip";
          stripRoot = false;
          hash = "sha256-/C0FkiMAms4woWo5aVO3g4nJ0r9dwjjmKvtXBeYl02s=";
        };
      in
        pkgs.runCommand "fonts" {} ''
          mkdir $out
          for style in Regular:regular Italic:italic Bold:bold BoldItalic:bold_italic; do
            cp ${libron}/Libron-''${style%:*}.ttf $out/libron_''${style#*:}.ttf
            cp ${pkgs.literata}/share/fonts/truetype/Literata-''${style%:*}.ttf $out/literata_''${style#*:}.ttf
          done
        '';
    };

    devShells.${system}.default = pkgs.mkShell {
      packages = [pkgs.jdk21 pkgs.gradle_9 android.androidsdk];
      ANDROID_HOME = sdk;
      JAVA_HOME = pkgs.jdk21.home;
      GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/${buildTools}/aapt2";
    };
  };
}
