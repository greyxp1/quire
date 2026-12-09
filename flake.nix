{
  description = "A fast, minimal Android EPUB reader";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = {nixpkgs, ...}: let
    system = "x86_64-linux";
    quireServer = pkgs:
      pkgs.rustPlatform.buildRustPackage {
        pname = "quire-server";
        version = "0.1.0";
        src = ./server;
        cargoLock.lockFile = ./server/Cargo.lock;
        nativeBuildInputs = [pkgs.pkg-config];
        buildInputs = [pkgs.sqlite];
        meta.mainProgram = "quire-server";
      };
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
      quire-server = quireServer pkgs;

      # Regenerate app/src/main/assets/dictionary.db from this output after changing the builder.
      dictionary = pkgs.runCommand "dictionary.db" {nativeBuildInputs = [pkgs.kotlin pkgs.sqlite];} ''
        HOME=$TMPDIR kotlin ${./tools/dictionary.main.kts} ${pkgs.wordnet}/dict | sqlite3 -bail $out
      '';

      # Copy into app/src/main/res/font after updating Libron.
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
          done
        '';
    };

    devShells.${system} = {
      default = pkgs.mkShell {
        packages = [pkgs.jdk21 pkgs.gradle_9 android.androidsdk];
        ANDROID_HOME = sdk;
        JAVA_HOME = pkgs.jdk21.home;
        GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/${buildTools}/aapt2";
      };

      server = pkgs.mkShell {
        inputsFrom = [(quireServer pkgs)];
        packages = [pkgs.clippy pkgs.rustfmt];
      };
    };

    nixosModules = rec {
      default = quire-server;
      quire-server = {
        config,
        lib,
        pkgs,
        ...
      }: let
        cfg = config.services.quire-server;
        inHome = path: path != null && lib.hasPrefix "/home/" (toString path);
      in {
        options.services.quire-server = with lib; {
          enable = mkEnableOption "the Quire sync server";
          package = mkOption {
            type = types.package;
            default = quireServer pkgs;
            defaultText = literalMD "built from this flake";
          };
          listenAddress = mkOption {
            type = types.str;
            default = "127.0.0.1:8080";
          };
          dataDir = mkOption {
            type = types.path;
            default = "/var/lib/quire";
          };
          booksDir = mkOption {
            type = types.nullOr types.path;
            default = null;
            description = "EPUB folder, read-only to the server. Defaults to the books folder in dataDir, which the service user can add books to.";
          };
          user = mkOption {
            type = types.str;
            default = "quire";
          };
          group = mkOption {
            type = types.str;
            default = "quire";
          };
        };

        config = lib.mkIf cfg.enable {
          users.users = lib.mkIf (cfg.user == "quire") {
            quire = {
              isSystemUser = true;
              inherit (cfg) group;
              home = cfg.dataDir;
            };
          };
          users.groups = lib.mkIf (cfg.group == "quire") {quire = {};};

          # The service UMask keeps the database and join code private to its user.
          systemd.tmpfiles.rules =
            ["d ${cfg.dataDir} 0700 ${cfg.user} ${cfg.group} -"]
            ++ lib.optional (cfg.booksDir == null) "d ${cfg.dataDir}/books 0700 ${cfg.user} ${cfg.group} -";

          systemd.services.quire-server = {
            description = "Quire sync server";
            wantedBy = ["multi-user.target"];
            after = ["network.target"];
            environment =
              {
                QUIRE_LISTEN = cfg.listenAddress;
                QUIRE_DATA_DIR = cfg.dataDir;
              }
              // lib.optionalAttrs (cfg.booksDir != null) {QUIRE_BOOKS_DIR = cfg.booksDir;};
            serviceConfig = {
              ExecStart = "${lib.getExe cfg.package} serve";
              User = cfg.user;
              Group = cfg.group;
              Restart = "on-failure";
              UMask = "0077";
              ReadWritePaths = [cfg.dataDir];
              ProtectSystem = "strict";
              ProtectHome =
                if inHome cfg.dataDir || inHome cfg.booksDir
                then "read-only"
                else true;
              PrivateTmp = true;
              PrivateDevices = true;
              ProtectProc = "invisible";
              ProcSubset = "pid";
              ProtectClock = true;
              ProtectHostname = true;
              ProtectKernelLogs = true;
              ProtectKernelModules = true;
              ProtectKernelTunables = true;
              ProtectControlGroups = true;
              NoNewPrivileges = true;
              CapabilityBoundingSet = "";
              RestrictAddressFamilies = ["AF_INET" "AF_INET6" "AF_UNIX"];
              RestrictNamespaces = true;
              RestrictRealtime = true;
              RestrictSUIDSGID = true;
              LockPersonality = true;
              MemoryDenyWriteExecute = true;
              SystemCallArchitectures = "native";
              SystemCallFilter = ["@system-service" "~@privileged"];
            };
          };
        };
      };
    };
  };
}
