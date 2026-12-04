# Find My Phone Using Voice (Android Starter Project)

Kumpletong starter Android project structure na may kasamang **GitHub Actions workflow** para awtomatikong mag-build ng debug APK (`app-debug.apk`) nang hindi nag-i-install ng mabigat na Android Studio.

## Paano I-build at I-download sa Phone
1. I-extract ang zip file na ito at i-upload/i-push ang lahat ng files at folders sa isang **GitHub repository**.
2. Pumunta sa **Actions** tab ng repository mo at hintaying matapos (o i-click ang **Run workflow** sa **Build Debug APK**).
3. Kapag natapos ang build, buksan ang workflow run at i-download ang `find-my-phone-debug-apk` artifact (`app-debug.apk`) papunta sa phone mo.
4. I-tap ang `app-debug.apk` sa phone mo para i-install (payagan ang **Install unknown apps** kung hihilingin).
