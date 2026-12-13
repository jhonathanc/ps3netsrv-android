.DEFAULT_GOAL := disc
.DELETE_ON_ERROR:

PS3DEV ?= /usr/local/ps3dev
PSL1GHT ?= $(PS3DEV)
export PS3DEV PSL1GHT
export PATH := $(PS3DEV)/bin:$(PS3DEV)/ppu/bin:$(PATH)

PYTHON ?= python3
HOST_CC ?= cc
FONT ?= /usr/share/fonts/truetype/dejavu/DejaVuSans.ttf
FONT_BOLD ?= /usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf
FONT_CJK ?= /usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc
FONT_CJK_BOLD ?= /usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc

BUILD ?= build
PSL1GHT_RUNTIME ?=
DISC := $(BUILD)/disc
GAME := $(DISC)/PS3_GAME
ELF := $(BUILD)/benchmark.elf
STRIPPED := $(BUILD)/benchmark.stripped.elf
SELF := $(GAME)/USRDIR/EBOOT.BIN
FONT_LICENSES := DEJAVU.TXT NOTOCJK.TXT
OBJECTS := $(patsubst src/%.c,$(BUILD)/%.o,$(wildcard src/*.c))
CPPFLAGS := -I$(BUILD) -I$(PSL1GHT)/ppu/include
PPU_CFLAGS := -std=gnu11 -O2 -Wall -Wextra -mcpu=cell -mhard-float -ffunction-sections -fdata-sections
LIBS := -lgcm_sys -lrsx -lio -lsysutil -lm -lrt -llv2
RUNTIME_INPUTS := $(if $(PSL1GHT_RUNTIME),$(addprefix $(PSL1GHT_RUNTIME)/,lv2-crt0.o lv2-crti.o lv2-crtn.o lv2.ld librt.a))
RUNTIME_FLAGS := $(if $(PSL1GHT_RUNTIME),-B$(PSL1GHT_RUNTIME)/ -L$(PSL1GHT_RUNTIME))

PSL1GHT_2020_REV := 6e565a70e927f55813babe86dc6f64149535f908
PSL1GHT_2020_SHA256 := ffa969a4f91bffdb9211340ea5010ade40b6b50fef10c62735514ac7b7c58929
RUNTIME_2020 := $(abspath build/runtime-2020)
RUNTIME_2020_ARCHIVE := $(RUNTIME_2020)/psl1ght-$(PSL1GHT_2020_REV).tar.gz

.PHONY: all disc disc-2020 debug test clean
all: disc
disc: $(SELF) $(DISC)/PS3_DISC.SFB $(GAME)/PARAM.SFO $(GAME)/ICON0.PNG \
	$(addprefix $(DISC)/LICENSES/,$(FONT_LICENSES))
debug: $(ELF) $(BUILD)/benchmark.fake.self

disc-2020: $(RUNTIME_2020)/.revision
	$(MAKE) BUILD=build/psl1ght-2020 PSL1GHT_RUNTIME="$(RUNTIME_2020)" disc debug

$(RUNTIME_2020_ARCHIVE):
	mkdir -p "$(@D)"
	curl -fLsS --retry 2 "https://codeload.github.com/ps3dev/PSL1GHT/tar.gz/$(PSL1GHT_2020_REV)" -o "$@.tmp"
	printf '%s  %s\n' "$(PSL1GHT_2020_SHA256)" "$@.tmp" | sha256sum -c
	mv "$@.tmp" "$@"

$(RUNTIME_2020)/.revision: $(RUNTIME_2020_ARCHIVE)
	printf '%s  %s\n' "$(PSL1GHT_2020_SHA256)" "$<" | sha256sum -c
	mkdir -p "$(RUNTIME_2020)/src"
	tar -xzf "$<" --strip-components=1 -C "$(RUNTIME_2020)/src"
	$(MAKE) -C "$(RUNTIME_2020)/src/ppu/crt" PSL1GHT="$(RUNTIME_2020)/src"
	$(MAKE) -C "$(RUNTIME_2020)/src/ppu/librt" PSL1GHT="$(RUNTIME_2020)/src"
	cp "$(RUNTIME_2020)/src/ppu/crt/ppu/"lv2-*.o "$(RUNTIME_2020)/src/ppu/crt/lv2.ld" \
	   "$(RUNTIME_2020)/src/ppu/librt/lib/ppu/librt.a" "$(RUNTIME_2020)/"
	printf '%s\n' "$(PSL1GHT_2020_REV)" > "$@"

$(BUILD)/%.o: src/%.c | $(BUILD)
	ppu-gcc $(CPPFLAGS) $(PPU_CFLAGS) -MMD -MP -c $< -o $@

$(BUILD)/ui.o: $(BUILD)/ui_assets.h

$(BUILD)/ui_assets.h: tools/make_ui_assets.py tools/ui_translations.json $(FONT) $(FONT_BOLD) $(FONT_CJK) $(FONT_CJK_BOLD) | $(BUILD)
	$(PYTHON) $< $@ tools/ui_translations.json $(FONT) $(FONT_BOLD) $(FONT_CJK) $(FONT_CJK_BOLD)

$(ELF): $(OBJECTS) $(RUNTIME_INPUTS)
	ppu-gcc $(RUNTIME_FLAGS) -mcpu=cell -Wl,--gc-sections $(OBJECTS) -L$(PSL1GHT)/ppu/lib $(LIBS) -o $@

$(STRIPPED): $(ELF) tools/verify_boot_elf.py
	ppu-strip $< -o $@
	sprxlinker $@
	$(PYTHON) tools/verify_boot_elf.py $@

$(SELF): $(STRIPPED)
	mkdir -p $(@D)
	make_self $< $@

$(BUILD)/benchmark.fake.self: $(STRIPPED)
	fself $< $@

$(DISC)/PS3_DISC.SFB: tools/make_assets.py
	mkdir -p $(@D)
	$(PYTHON) $< sfb $@

$(GAME)/PARAM.SFO: tools/disc.xml
	mkdir -p $(@D)
	sfo.py -f $< $@

$(GAME)/ICON0.PNG: tools/make_assets.py
	mkdir -p $(@D)
	$(PYTHON) $< icon $@

$(DISC)/LICENSES/%.TXT: bundle/LICENSES/%.TXT
	mkdir -p "$(@D)"
	cp "$<" "$@"

$(BUILD)/benchmark-tests: tests/benchmark_tests.c src/benchmark.c src/benchmark.h | $(BUILD)
	$(HOST_CC) -std=c11 -O2 -Wall -Wextra -Werror -Isrc tests/benchmark_tests.c src/benchmark.c -o $@

$(BUILD)/worker-tests: tests/worker_tests.c src/worker.c src/benchmark.c src/worker.h src/benchmark.h $(wildcard tests/lv2/sys/*.h) | $(BUILD)
	$(HOST_CC) -std=c11 -O2 -Wall -Wextra -Werror -pthread -Isrc -Itests/lv2 tests/worker_tests.c src/worker.c src/benchmark.c -o $@

test: $(BUILD)/benchmark-tests $(BUILD)/worker-tests
	./$(BUILD)/benchmark-tests
	./$(BUILD)/worker-tests

$(BUILD):
	mkdir -p $@

clean:
	rm -rf $(BUILD)

-include $(OBJECTS:.o=.d)
