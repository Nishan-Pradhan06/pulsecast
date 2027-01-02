@echo off
echo Building PulseCast.exe (requires pyinstaller: pip install pyinstaller)...
pyinstaller --onefile --noconsole --name PulseCast --add-data "pulsecast_receiver.py;." pulsecast_gui.py
echo Done! Output: dist\PulseCast.exe
