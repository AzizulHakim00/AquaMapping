# AquaMapper

A local web app for operating AquaMapper and mapping pH, relative turbidity, and temperature at predefined sampling points. It supports a hardware-free simulator and an ESP32-connected mode. The app implements the dark graphite and cyan design for desktop and phone layouts.

## Run on Windows

Install a Java 21 JDK. In PowerShell, open the repository folder and run:

```powershell
.\mvnw.cmd spring-boot:run
```

On macOS or Linux, run `./mvnw spring-boot:run`. The Maven Wrapper downloads Maven and the dependencies the first time. Open [http://localhost:8080](http://localhost:8080). The startup log lists a temporary password for each account when you have not set one.

| Account | Access |
| --- | --- |
| `operator@aquamapper.local` | Drive and stop the simulator, collect samples, create sessions, configure faults, and use maps and exports. |
| `viewer@aquamapper.local` | View readings, maps, sample history, and exports. |

## Collect a sample

1. Sign in as the operator. The default session is **Training Tank**. You can create another from **Settings**.
2. Press and hold a direction to drive. Release to stop, or press **STOP**.
3. In the sampling grid, choose a point from `A1` to `D4` in simulation mode or `A1` to `C3` in ESP32 mode and select **Capture sample**. The simulator takes about 1.4 seconds. You can cancel while a capture is in progress.
4. The sampling grid and **Maps** show cell averages and valid reading counts. Use **Sample Log** to filter by point or date and export the matching records as CSV. The UI shows Dhaka time. CSV timestamps are Unix seconds in UTC.
5. In **Settings**, enable a missing reading or disconnect the simulator to practice handling unavailable data. Clear the setting to restore normal readings.

Sessions and completed records survive restarts in the file-backed database under `data/`. Missing readings are preserved as blanks in the CSV and excluded from the corresponding average. Simulation records are marked `SIMULATION`.

To generate an offline HTML report from a downloaded CSV:

```powershell
python tools/analyze.py AquaMapper_samples.csv analysis.html
```

## Verify and package

```powershell
.\mvnw.cmd verify
java -jar target/aquamapper-1.0.0.jar
```

The integration suite checks movement timeout, late commands, fault handling, cancellation, repeat sampling, cached map updates, CSV, permissions, CSRF, and JWT revocation. A loopback ESP32 stub exercises real-mode routing, telemetry, capture, and isolation from simulated sessions.

## Configuration

| Environment variable | Behavior |
| --- | --- |
| `PORT` | HTTP or HTTPS port, default `8080`. |
| `AQUAMAPPER_OPERATOR_PASSWORD`, `AQUAMAPPER_VIEWER_PASSWORD` | Set private passwords of at least 12 characters and at most 72 UTF-8 bytes. Local runs generate temporary passwords when these variables are absent. |
| `AQUAMAPPER_SECURE_COOKIES` | Set to `true` when serving over HTTPS. Requires configured passwords. |
| `AQUAMAPPER_BIND` | Defaults to `127.0.0.1`. For trusted LAN access, bind to the LAN address and configure HTTPS and secure cookies. |
| `AQUAMAPPER_DB` | Optional H2 JDBC URL. The default is `jdbc:h2:file:./data/aquamapper`. |
| `AQUAMAPPER_JWT_KEY` | Optional Base64-encoded signing key generated from at least 32 random bytes. The app generates a key at startup by default. Restarting signs users out. |

For phone access, run the server on your computer and connect the phone to the same Wi-Fi network. Serve the app over HTTPS with a certificate the phone trusts. You can configure Spring Boot TLS with a PKCS#12 keystore using `SERVER_SSL_ENABLED=true`, `SERVER_SSL_KEY_STORE=file:/path/to/keystore.p12`, `SERVER_SSL_KEY_STORE_TYPE=PKCS12`, and `SERVER_SSL_KEY_STORE_PASSWORD`. Set `AQUAMAPPER_SECURE_COOKIES=true`, use the certificate's LAN hostname or IP, and allow the app port on your private network.

Browser authentication uses a 30-minute JWT in an HttpOnly, SameSite=Strict cookie. HTTPS mode adds Secure. State-changing requests require CSRF protection, and sign-out revokes the JWT. The server rate-limits sign-in attempts. Caffeine caches derived map summaries. Live state, command responses, and private exports are served with `Cache-Control: no-store`.

## ESP32 mode

Start with the [ESP32 bench guide](docs/ESP32-bench.md). It covers firmware setup, the USB-only connection check, probe calibration and dry motor tests. Use the same dashboard in `esp32` mode after flashing the board. Hardware sessions and exports are separated from simulation sessions. CSV retains both the calibrated readings and raw analog millivolts.

The [firmware](firmware/AquaMapper/AquaMapper.ino) is for a classic ESP32 with Arduino core 3.3.5. Motor output and sensor inputs start disabled in the [configuration](firmware/AquaMapper/config.h). The board enforces a 650 ms movement command lease even if the dashboard or Wi-Fi goes down.

## Clearwater Pond 3D desktop display

With the [AquaMapper 3D desktop app](https://github.com/AzizulHakim00/OpengL_Auqamap), set `AQUAMAPPER_POND_FRAME` to a writable local file path before starting the web server in simulation mode. Start the desktop app on the same computer with `--dashboard` and that path. Leave the variable unset for the regular simulator. ESP32 mode does not use the pond feed.

The pond and web simulator both use the 16-point A1–D4 grid. Existing records remain available. From Boat Monitor, select a point and click **Pilot to selected point**, or use the direction controls. The boat stops at the destination. Use **Capture sample** after arrival to lower the probes and record the simulated readings from that location in the current session. **STOP** cancels navigation, and the existing movement lease also stops it if the browser loses focus or disconnects. The desktop display uses the same pose, actuator inputs, capture progress, and readings as the website.

Click **Start continuous survey** in the pond controls to visit all 16 points repeatedly. The dashboard starts a capture at each arrival and saves it in the selected session. Between passes it waits six seconds. Keep the dashboard focused while the survey runs. **STOP**, loss of focus, or a disconnected simulator stops the run. Completed readings stay in the session and can be exported from **Sample Log**.

In the connected pond's **Boat Monitor**, operators can use the arrow keys. Up moves forward, Down reverses, and Left and Right turn the boat. Release the key to stop, or press **Esc** to stop motion and end a continuous survey. Arrow shortcuts are available while piloting in Boat Monitor. When an input has focus, its normal keyboard controls apply.
