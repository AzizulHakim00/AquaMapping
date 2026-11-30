# AquaMapper ESP32 bench setup

The initial prototype uses an ESP32 DevKit V1 (ESP32-WROOM-32), a TB6612FNG driver, two geared DC motors, a PH-4502C kit, an analog turbidity module and an externally powered DS18B20. The dashboard runs on the laptop. The laptop connects to the boat's private Wi-Fi access point.

## 1. Test the ESP32 by itself

1. Connect the ESP32 to the laptop with a USB data cable. Keep the motor supply disconnected and leave all four enable switches in [config.h](../firmware/AquaMapper/config.h) set to `false`.
2. In Arduino IDE, add `https://espressif.github.io/arduino-esp32/package_esp32_index.json` under Additional Boards Manager URLs. Install **esp32 by Espressif Systems 3.3.5**, **OneWire 2.3.8** and **DallasTemperature 4.0.5**. Select **ESP32 Dev Module** and the board's COM port.
3. Copy [secrets.example.h](../firmware/AquaMapper/secrets.example.h) to `firmware/AquaMapper/secrets.h`. Choose a unique Wi-Fi password with 16–63 characters. Generate a separate device key with the PowerShell command below and copy its 64 hexadecimal characters into `AQUA_DEVICE_KEY`. Keep `secrets.h` and both credentials private.

   ```powershell
   $aquaKeyBytes = New-Object byte[] 32
   $aquaRng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
   $aquaRng.GetBytes($aquaKeyBytes)
   $aquaRng.Dispose()
   [BitConverter]::ToString($aquaKeyBytes).Replace('-', '').ToLowerInvariant()
   ```

4. Upload [AquaMapper.ino](../firmware/AquaMapper/AquaMapper.ino). The serial monitor at 115200 should show the access point address `192.168.4.1` and `Motor output: locked`.
5. Build the web app while your laptop has internet access. Then join the **AquaMapper** Wi-Fi network from that laptop and run the packaged app. Enter the same 64-character device key at the prompt. The app needs its dependencies only during the build.

   ```powershell
   .\mvnw.cmd -DskipTests package
   $env:AQUAMAPPER_ESP32_KEY = Read-Host 'Enter the ESP32 device key'
   java -jar target/aquamapper-1.0.0.jar --spring.profiles.active=esp32
   ```

6. Open [http://localhost:8080](http://localhost:8080). Sign in as `operator@aquamapper.local` using the configured password or the local startup password printed in PowerShell. Expect **ESP32 Mode**, **Connected**, dashes for the unwired sensors and **Motors locked**. The default hardware session is **Field Test**.

The firmware access point accepts one Wi-Fi station so the laptop can act as the bridge. The browser sends commands only to Spring Boot. The laptop-to-ESP32 link uses HTTP and a separate key inside a dedicated WPA2 network. Reserve that network for the bench laptop. Leave the ESP32 bridge off shared networks and the internet. [Espressif Wi-Fi API](https://docs.espressif.com/projects/arduino-esp32/en/latest/api/wifi.html)

## 2. Connect one sensor at a time

Disconnect power before changing wiring. Use the pin labels and voltage specifications on your actual modules. Wire a common ground between the ESP32 and every powered module. Keep the motor supply disconnected throughout sensor setup.

| Module | Signal connection | Enable after wiring |
| --- | --- | --- |
| DS18B20 | DATA to GPIO23 with 4.7 kΩ pull-up to 3.3 V. Power its VDD at 3.3 V and connect ground. Confirm your probe cable's pinout. | `READ_TEMPERATURE` |
| PH-4502C | Analog output through voltage scaling to GPIO34 (ADC1). Connect the BNC electrode to the pH board. | `READ_PH_ADC` |
| Turbidity module | Analog output through voltage scaling to GPIO35 (ADC1). Select analog mode if the module has a mode switch. | `READ_TURBIDITY_ADC` |

Some analog modules exceed the ESP32 input range. Measure each analog output and the divider node with a meter before connecting it to the ESP32. For a verified single-ended 0–5 V output, a 10 kΩ series resistor from the module output and a 10 kΩ resistor from the ADC node to ground halve the voltage to at most 2.5 V. Confirm readings in the usable ADC range for your board and calibrate through the same circuit. [Espressif ADC guide](https://docs.espressif.com/projects/arduino-esp32/en/latest/api/adc.html) · [DFRobot analog turbidity reference](https://wiki.dfrobot.com/sen0189/docs/18001) · [DS18B20 datasheet](https://www.analog.com/media/en/technical-documentation/data-sheets/DS18B20.pdf)

- **Temperature:** Enable the probe, restart, and compare the live reading with a reference thermometer.
- **pH:** Open **Settings** and record stable ADC-side readings for pH 7 and pH 4 buffers. Enter the measured millivolts in `PH7_MV` and `PH4_MV`. Reflash and check a known buffer against the dashboard. The code is calibrated for the interval between the entered references. Validate with appropriate buffers before reporting accuracy beyond that interval.
- **Turbidity:** Use clear water and a repeatable cloudy reference. Enter the respective ADC-side millivolts in `CLEAR_MV` and `CLOUDY_MV`. Reflash and check that the references read near 0 and 100 on the relative turbidity scale. Record the reference preparation so future readings can be compared. The app reports a relative index.

A disconnected analog probe can leave a floating input. Only enable the wired probes and inspect raw readings for implausible values. Missing or uncalibrated values appear as dashes. A hardware capture starts when the boat is stopped, waits 20 seconds for probe settling and then averages five new sensor frames. A metric missing from any of those frames stays blank. The capture fails if none of the three metrics has a complete set. Verify a saved capture through **Maps**, **Sample Log**, and CSV.

## 3. Test motion on a dry bench

Use a current-limited motor supply matched to the motor and driver ratings. Check the motors' stall current against the actual TB6612FNG carrier's rating. Connect TB6612FNG logic VCC to 3.3 V, VM to the motor supply, and grounds together. Add a pull-down such as 10 kΩ from STBY to ground so the driver stays disabled during ESP32 reset. Do not power motors from the ESP32's 3.3 V rail. Keep a physical switch on the motor supply within reach. [TB6612FNG datasheet](https://toshiba.semicon-storage.com/info/TB6612FNG_datasheet_en_20141001.pdf?did=10660&prodName=TB6612FNG)

| Signal | GPIO | Signal | GPIO |
| --- | ---: | --- | ---: |
| PWMA | 25 | PWMB | 14 |
| AIN1 | 26 | BIN1 | 32 |
| AIN2 | 27 | BIN2 | 33 |
| STBY | 13 | | |

Secure the hull or motor assembly with paddle wheels clear of obstructions. Begin with the motor supply off. Set `ENABLE_MOTORS = true`, reflash, turn on the motor supply and test at low power. If one wheel turns backwards, correct the corresponding `INVERT_LEFT` or `INVERT_RIGHT` setting with motor power off.

| Check | Expected observation |
| --- | --- |
| Hold and release each direction | The corresponding drive works while held and stops on release. |
| Press **STOP** from a second signed-in dashboard tab | Both motors stop. |
| Hold a direction and disconnect laptop Wi-Fi | STBY drops after the board's 650 ms command timeout plus watchdog scheduling delay. Measure actual timing at STBY on your board. |
| Restore Wi-Fi or reset the ESP32 | Motors stay stopped until a new hold command. |
| Try movement during a capture | The dashboard blocks drive commands until capture ends or is cancelled. |

Fill in your measured stop time and motor direction results before a supervised water test. Keep the electronics dry and tether the prototype during its first water run.
