cmake_minimum_required(VERSION 3.22.1)
project(nemo_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# ---------------------------------------------------------------------------
# llama.cpp
#  - Si existe la carpeta  app/src/main/cpp/llama.cpp  se usa esa (recomendado:
#    git clone https://github.com/ggml-org/llama.cpp app/src/main/cpp/llama.cpp).
#  - Si no, CMake la descarga sola con FetchContent (necesita git + internet).
#  Cambia LLAMA_CPP_TAG a una etiqueta concreta (p. ej. b6000) para builds
#  reproducibles. Con "master" siempre tendrás soporte de las últimas arquitecturas.
# ---------------------------------------------------------------------------
set(LLAMA_CPP_TAG "master" CACHE STRING "Rama o etiqueta de llama.cpp")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)
# Sin -march=native (compilamos en x86 para ARM). Perfil seguro: ARMv8.2 + dotprod + fp16
# (Snapdragon 7/8, Dimensity 8/9, Exynos 2100+, Tensor). Evita SIGILL en gama media-alta.
set(GGML_NATIVE          OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)

if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    add_subdirectory(llama.cpp llama_build EXCLUDE_FROM_ALL)
else()
    include(FetchContent)
    FetchContent_Declare(llama_cpp
        GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
        GIT_TAG        ${LLAMA_CPP_TAG}
        GIT_SHALLOW    TRUE)
    FetchContent_MakeAvailable(llama_cpp)
endif()

add_library(nemo_jni SHARED llama_jni.cpp)
find_library(log-lib log)
target_link_libraries(nemo_jni PRIVATE llama ${log-lib})
target_compile_options(nemo_jni PRIVATE -O3 -fvisibility=hidden)
