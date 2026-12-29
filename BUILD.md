# Building Wagoe Uberjar

This document describes how to build and run the Wagoe application as a standalone uberjar.

## Prerequisites

- Clojure CLI tools (1.12+)
- Java 21 or higher
- Git (for version numbering)

## Building the Uberjar

### Clean Build Artifacts

```bash
clojure -T:build clean
```

### Build Uberjar

```bash
clojure -T:build uber
```

This will:
- Clean the `target/` directory
- Copy source files and resources
- Compile the main namespace for faster startup
- Package all dependencies including database drivers (SQLite, PostgreSQL, H2, MySQL)
- Create `target/wagoe-<version>-standalone.jar`, where `<version>` is the library-suite
  version read from `libs/core/build.clj`. Ask for it with
  `clojure -T:build print-version`, or for the full path `clojure -T:build print-uber-file`.

The resulting jar file is approximately 160MB and includes:
- All Clojure source code
- All dependencies (Integrant, Ring, Reitit, Logback, etc.)
- Database drivers (SQLite, PostgreSQL, H2, MySQL)
- Configuration files (logback.xml)
- Static resources

### Bundled third-party licenses

`b/uber` explodes every dependency jar onto one tree, and some jars ship
`META-INF/LICENSE` as a **file** while others ship `META-INF/license/` as a
**directory** — the same path on a case-insensitive filesystem. They cannot both
be written, so `build.clj` excludes the top-level and `META-INF` `LICENSE`/`NOTICE`
entries.

Still shipped, because they do not collide: `META-INF/licenses/` (plural — the
ongres/scram texts bundled inside the PostgreSQL driver) and the
`META-INF/LICENSE-*.txt` variants.

**Redistribution note:** several bundled dependencies are Apache-2.0, whose
section 4(d) asks that a `NOTICE` file be carried with derivative works. Dropping
`NOTICE` is common practice for uberjars, but if you redistribute this artifact
externally, ship the dependency notices alongside it (for example generated into
`target/` and copied next to the jar) rather than relying on the jar contents.
The framework itself is EPL-2.0 (see `LICENSE`).

## Running the Uberjar

### Server Mode (Default)

Start the HTTP server:

```bash
java -jar target/wagoe-*-standalone.jar
```

Or explicitly:

```bash
java -jar target/wagoe-*-standalone.jar server
```

The server will:
- Load configuration from environment or defaults
- Initialize the database
- Start HTTP server on port 3000 (configurable via `HTTP_PORT`)
- Log to console and `logs/` directory
- Run until Ctrl+C is pressed

### CLI Mode

Run CLI commands:

```bash
java -jar target/wagoe-*-standalone.jar cli user list
java -jar target/wagoe-*-standalone.jar cli user create --email test@example.com
```

### Help

Show usage information:

```bash
java -jar target/wagoe-*-standalone.jar help
```

## Configuration

### Environment Variables

- `HTTP_PORT` - HTTP server port (default: 3000)
- `HTTP_HOST` - HTTP server host (default: 0.0.0.0)
- `WAG_ENV` - Environment profile (dev, prod, test). Unset or blank means dev.

### Running in Production

```bash
WAG_ENV=prod HTTP_PORT=8080 java -jar target/wagoe-*-standalone.jar server
```

### Database Configuration

The uberjar includes all database drivers. Configure the active database in `resources/conf/{env}/config.edn`:

```edn
:wagoe/sqlite {:db "production.db"}
;; or
:wagoe/postgresql {:host "localhost" :port 5432 ...}
```

## Logging

Logging is configured via `resources/logback.xml` (included in the jar).

Logs are written to:
- Console (stdout)
- `logs/wagoe.log` - Main application log
- `logs/audit.log` - Audit events
- `logs/security.log` - Security events

To change log levels without rebuilding:
1. Extract logback.xml from the jar
2. Modify it
3. Place it in the same directory as the jar
4. Run with: `java -Dlogback.configurationFile=./logback.xml -jar wagoe.jar`

Or, with an environment variable that Java reads itself:
```bash
JAVA_TOOL_OPTIONS="-Dlogback.configurationFile=/path/to/logback.xml" java -jar wagoe.jar
```

## Performance Tuning

### JVM Options

```bash
java -Xmx2g -Xms512m -XX:+UseG1GC -jar wagoe.jar
```

### Recommended Production Settings

```bash
java \
  -Xmx2g \
  -Xms512m \
  -XX:+UseG1GC \
  -XX:MaxGCPauseMillis=200 \
  -Dlogback.configurationFile=/etc/wagoe/logback.xml \
  -jar wagoe.jar server
```

## Docker Deployment

Create a `Dockerfile`:

```dockerfile
FROM eclipse-temurin:21-jre-alpine

WORKDIR /app

COPY target/wagoe-*-standalone.jar wagoe.jar
COPY resources/conf/prod/config.edn /app/config/config.edn

ENV WAG_ENV=prod
ENV HTTP_PORT=8080

EXPOSE 8080

CMD ["java", "-jar", "wagoe.jar", "server"]
```

Build and run:

```bash
docker build -t wagoe:latest .
docker run -p 8080:8080 wagoe:latest
```

## Systemd Service

Create `/etc/systemd/system/wagoe.service`:

```ini
[Unit]
Description=Wagoe HTTP Server
After=network.target

[Service]
Type=simple
User=wagoe
WorkingDirectory=/opt/wagoe
Environment="WAG_ENV=prod"
Environment="HTTP_PORT=8080"
ExecStart=/usr/bin/java -Xmx2g -jar /opt/wagoe/wagoe.jar server
Restart=on-failure
RestartSec=10

[Install]
WantedBy=multi-user.target
```

Enable and start:

```bash
sudo systemctl enable wagoe
sudo systemctl start wagoe
sudo systemctl status wagoe
```

## Troubleshooting

### Check Version

```bash
unzip -p target/wagoe-*-standalone.jar META-INF/MANIFEST.MF
```

### Verify Main Class

```bash
jar tf target/wagoe-*-standalone.jar | grep "wagoe/main"
```

### Test Database Drivers

```bash
jar tf target/wagoe-*-standalone.jar | grep -E "(sqlite|postgresql|h2|mysql)"
```

### Enable Debug Logging

```bash
java -Dlogback.debug=true -jar wagoe.jar
```

## Build Automation

### CI/CD Pipeline Example (GitHub Actions)

```yaml
name: Build Uberjar

on:
  push:
    tags:
      - 'v*'

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      # Pin actions to a commit: a tag can be moved to other code
      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1
      - uses: actions/setup-java@b6effb05e454b25005698d916606bdc6ffcbf961 # v5.7.0
        with:
          distribution: temurin
          java-version: '21'
      - uses: DeLaGuardo/setup-clojure@6d46099eae24853c33c0482f2bb54edf4f1a4c74 # 13.7.0
        with:
          cli: 1.12.6.1673
      - run: clojure -T:build uber
      - uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2
        with:
          name: wagoe-uberjar
          path: target/wagoe-*-standalone.jar
```

## File Size Optimization

Current uberjar is ~60MB. To reduce size:

1. **Exclude unused drivers** - Modify `build.clj` to include only needed drivers
2. **Use ProGuard** - Shrink and optimize the jar
3. **GraalVM native-image** - Compile to native binary (advanced)

### Example: SQLite Only

In `build.clj`, change:

```clojure
(def basis (b/create-basis {:project "deps.edn"
                            :aliases [:db]}))
```

To:

```clojure
(def basis (b/create-basis {:project "deps.edn"
                            :extra-deps {'org.xerial/sqlite-jdbc {:mvn/version "3.51.0.0"}}}))
```

## Support

For issues or questions:
- Check logs in `logs/` directory
- Review configuration in `resources/conf/`
- Consult the main README.md
