cmake_minimum_required(VERSION 3.22.1)
project(onlymecall C)

set(RNNOISE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/rnnoise)

# NOTE: the x86/ sources and RNN_ENABLE_X86_RTCD are deliberately omitted -
# we only target ARM. NEON is picked up automatically by vec.h via __ARM_NEON,
# so no explicit flag is needed. config.h is also not required: every source
# guards its include behind HAVE_CONFIG_H, which we never define.
add_library(rnnoise_jni SHARED
        rnnoise_jni.c
        ${RNNOISE_DIR}/src/denoise.c
        ${RNNOISE_DIR}/src/rnn.c
        ${RNNOISE_DIR}/src/pitch.c
        ${RNNOISE_DIR}/src/kiss_fft.c
        ${RNNOISE_DIR}/src/celt_lpc.c
        ${RNNOISE_DIR}/src/nnet.c
        ${RNNOISE_DIR}/src/nnet_default.c
        ${RNNOISE_DIR}/src/parse_lpcnet_weights.c
        ${RNNOISE_DIR}/src/rnnoise_data.c
        ${RNNOISE_DIR}/src/rnnoise_tables.c
)

target_include_directories(rnnoise_jni PRIVATE
        ${RNNOISE_DIR}/include
        ${RNNOISE_DIR}/src
)

target_compile_options(rnnoise_jni PRIVATE -O3 -fvisibility=hidden)
target_link_options(rnnoise_jni PRIVATE "-Wl,-z,max-page-size=16384")

# rnnoise_data.c is ~76 MB of generated weight tables. There is nothing for the
# optimiser to do in it, and -O3 makes the compile take minutes and eat RAM, so
# knock it down to -O0 purely for build speed.
set_source_files_properties(${RNNOISE_DIR}/src/rnnoise_data.c
        PROPERTIES COMPILE_OPTIONS "-O0")

find_library(log-lib log)
target_link_libraries(rnnoise_jni ${log-lib} m)
