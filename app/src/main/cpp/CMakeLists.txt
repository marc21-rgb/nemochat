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

# RENDIMIENTO: se compilan varias variantes del motor de CPU (ARMv8.0 … ARMv9.2, con dotprod, fp16,
# i8mm, SVE…) como librerías separadas, y en el móvil se carga SOLO la más rápida que soporte su
# procesador (ggml_backend_load_all_from_path). Así se aprovechan las instrucciones modernas sin
# riesgo de «instrucción ilegal» en móviles más antiguos. Es la misma configuración que usa el
# ejemplo oficial de llama.cpp para Android.
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE          OFF CACHE BOOL "" FORCE)   # sin -march=native (compilamos en x86 para ARM)

# GPU opcional (Vulkan): se compila como librería aparte (libnemo-gpu-vulkan.so) que solo se carga si el
# usuario activa la casilla en Configuración. Necesita glslc (viene en el NDK) y las cabeceras SPIRV.
option(NEMO_GPU "Compilar el backend de GPU (Vulkan)" ON)
if(NEMO_GPU)
    set(_glslc "${ANDROID_NDK}/shader-tools/linux-x86_64/glslc")
    if(EXISTS "${_glslc}")
        set(Vulkan_GLSLC_EXECUTABLE "${_glslc}" CACHE FILEPATH "" FORCE)
        set(GGML_VULKAN ON CACHE BOOL "" FORCE)
        # El NDK trae vulkan.h pero no vulkan.hpp: se descargan las cabeceras oficiales completas.
        include(FetchContent)
        FetchContent_Declare(vk_headers GIT_REPOSITORY https://github.com/KhronosGroup/Vulkan-Headers.git
            GIT_TAG main GIT_SHALLOW TRUE)
        FetchContent_GetProperties(vk_headers)
        if(NOT vk_headers_POPULATED)
            FetchContent_Populate(vk_headers)
        endif()
        include_directories(BEFORE "${vk_headers_SOURCE_DIR}/include")
        FetchContent_Declare(spv_headers GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Headers.git
            GIT_TAG main GIT_SHALLOW TRUE)
        FetchContent_GetProperties(spv_headers)
        if(NOT spv_headers_POPULATED)
            FetchContent_Populate(spv_headers)
        endif()
        include_directories(BEFORE "${spv_headers_SOURCE_DIR}/include")
        # Al compilar para Android CMake solo busca paquetes en el NDK; dejamos que mire también en el sistema.
        set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH)
        foreach(_d /usr/share/cmake/SPIRV-Headers /usr/lib/cmake/SPIRV-Headers /usr/share/cmake/spirv-headers)
            if(EXISTS "${_d}/SPIRV-HeadersConfig.cmake")
                set(SPIRV-Headers_DIR "${_d}" CACHE PATH "" FORCE)
            endif()
        endforeach()
        message(STATUS "NemoChat: backend Vulkan activado (${_glslc})")
    else()
        message(WARNING "NemoChat: no se encontró glslc; se compila sin GPU")
    endif()
endif()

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

if(TARGET ggml-vulkan)
    # Nombre distinto para que ggml_backend_load_all_from_path NO lo cargue solo.
    set_target_properties(ggml-vulkan PROPERTIES OUTPUT_NAME "nemo-gpu-vulkan")
    add_dependencies(nemo_jni ggml-vulkan)
endif()
