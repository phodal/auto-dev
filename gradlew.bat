@echo off
rem Keep one Gradle build and toolchain for every repository entry point.
call "%~dp0autodev4\gradlew.bat" --project-dir "%~dp0autodev4" %*
exit /b %ERRORLEVEL%
