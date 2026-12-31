SHELL := /bin/bash

GRADLE := ./gradlew
SDK_DIR := $(or $(ANDROID_SDK_ROOT),$(ANDROID_HOME),$(shell sed -n 's/^sdk\.dir=//p' local.properties 2>/dev/null),$(HOME)/Android/Sdk)
export ANDROID_HOME ?= $(SDK_DIR)
ADB ?= $(if $(wildcard $(SDK_DIR)/platform-tools/adb),$(SDK_DIR)/platform-tools/adb,adb)
EMULATOR ?= $(if $(wildcard $(SDK_DIR)/emulator/emulator),$(SDK_DIR)/emulator/emulator,emulator)
SCRCPY ?= scrcpy
AVD ?= medium_phone
SERIAL ?= emulator-5554
PACKAGE := com.chmouel.chouterm
ACTIVITY := $(PACKAGE)/.MainActivity
DEBUG_APK := app/build/outputs/apk/debug/app-debug.apk
OPTIMIZED_APK := app/build/outputs/apk/optimized/app-optimized.apk

# Resolve once so install and launch use the same phone. Wireless serials can contain spaces.
ifneq ($(filter install run logcat phone,$(MAKECMDGOALS)),)
ifndef PHONE
PHONE := $(shell $(ADB) devices | awk -F'\t' '!/^emulator-/ && $$2=="device" {serial=$$1; n++} END {if(n>=1) print serial}')
endif
endif
export PHONE
ADB_PHONE := $(ADB) -s "$$PHONE"
ADB_EMULATOR := $(ADB) -s "$(SERIAL)"

.PHONY: help build optimized release nightly release-apk bundle test test-phone test-release lint check clean phone install run logcat emulator run-bg run-emulator stop

help:
	@printf '%s\n' \
		'make run            Install and launch the optimized APK on the phone (PHONE=...)' \
		'make install        Update the phone in place without launching' \
		'make logcat         Follow ChouTerm logs on the phone' \
		'make build          Build the debug APK' \
		'make optimized      Build the R8-shrunk phone APK' \
		'make emulator       Start the emulator (AVD=$(AVD) SERIAL=$(SERIAL))' \
		'make run-bg         Install and launch debug on the emulator' \
		'make run-emulator   Run debug on the emulator with scrcpy' \
		'make stop           Stop the emulator' \
		'make test / lint    Run local tests or Android lint' \
		'make check          Run tests, lint and both local builds' \
		'make release        Publish a stable GitHub release and submit it to F-Droid' \
		'make nightly        Force a signed GitHub nightly from main' \
		'make release-apk    Build the unsigned release APK' \
		'make bundle         Build the release AAB' \
		'make clean          Remove build outputs'

build:
	$(GRADLE) assembleDebug

optimized:
	$(GRADLE) assembleOptimized

release:
	./hack/release

nightly:
	./hack/release --nightly

release-apk:
	$(GRADLE) assembleRelease

bundle:
	$(GRADLE) bundleRelease

test-phone:
	hack/test-phone

.PHONY: test-native
test-native:
	hack/build-native test

test-release:
	hack/test-release
	hack/test-reproducible
	hack/test-fdroid

test: test-phone test-native test-release
	$(GRADLE) testDebugUnitTest

lint:
	$(GRADLE) lintDebug

check: test-phone test-native test-release
	$(GRADLE) testDebugUnitTest lintDebug assembleDebug assembleOptimized

clean:
	$(GRADLE) clean

phone:
	@case "$$PHONE" in \
		'') echo 'Connect one physical phone or set PHONE=<serial>.' >&2; exit 1 ;; \
		emulator-*) echo 'Use make run-emulator for an emulator.' >&2; exit 1 ;; \
	esac

install: phone optimized
	$(ADB_PHONE) install -r '$(OPTIMIZED_APK)'

run: install
	$(ADB_PHONE) shell am start -n '$(ACTIVITY)'

logcat: phone
	@pid=$$($(ADB_PHONE) shell pidof -s '$(PACKAGE)' | tr -d '\r'); \
	[ -n "$$pid" ] || { echo 'Start ChouTerm with make run first.' >&2; exit 1; }; \
	$(ADB_PHONE) logcat --pid="$$pid"

emulator:
	@[[ "$(SERIAL)" =~ ^emulator-[0-9]+$$ ]] || { echo 'Set SERIAL=emulator-<port>.' >&2; exit 1; }
	@if ! $(ADB_EMULATOR) get-state >/dev/null 2>&1; then \
		$(EMULATOR) -list-avds | grep -Fxq '$(AVD)' || { echo 'AVD $(AVD) not found.' >&2; exit 1; }; \
		mkdir -p build; \
		$(EMULATOR) @$(AVD) -port $(patsubst emulator-%,%,$(SERIAL)) -no-window $(EMULATOR_FLAGS) >build/emulator.log 2>&1 & \
	fi

run-bg: emulator build
	@timeout 120 $(ADB_EMULATOR) wait-for-device
	@for i in {1..120}; do \
		[ "$$($(ADB_EMULATOR) shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && exit 0; \
		sleep 1; \
	done; echo 'Emulator boot timed out.' >&2; exit 1
	$(ADB_EMULATOR) install -r '$(DEBUG_APK)'
	$(ADB_EMULATOR) shell am start -n '$(ACTIVITY)'

run-emulator: run-bg
	$(SCRCPY) -s "$(SERIAL)"

stop:
	$(ADB_EMULATOR) emu kill
