add_library(framephone_camera STATIC src/camera_source.cpp src/frametop_ring.cpp)
target_include_directories(framephone_camera PUBLIC include)
target_compile_options(framephone_camera PRIVATE -Wall -Wextra -Wpedantic -Wconversion -Wsign-conversion)

# pkexec launches the broker outside the packaged runtime.
add_executable(framephone-camd broker/camd.c broker/tp.c broker/xrcams.c)
set_target_properties(framephone-camd PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)
target_compile_options(framephone-camd PRIVATE -Wall -Wextra)
target_link_options(framephone-camd PRIVATE -static)
target_link_libraries(framephone-camd PRIVATE m)
install(TARGETS framephone-camd RUNTIME DESTINATION bin)
install(FILES LICENSE THIRD_PARTY_NOTICES.md DESTINATION share/framephone/camera)
install(FILES broker/LICENSE.Frametop broker/LICENSE.FrameEyeCameraFeed
        DESTINATION share/framephone/camera/broker)

if(BUILD_TESTING)
    foreach(component camera_source frametop_ring)
        add_executable(test_${component} tests/test_${component}.cpp)
        target_link_libraries(test_${component} PRIVATE framephone_camera)
        add_test(NAME ${component} COMMAND test_${component})
    endforeach()
    add_test(NAME broker_help COMMAND framephone-camd --help)
endif()
