# Native engine host test
Runs the C++ RAW engine on a PC with synthetic noisy frames and prints PSNR, flat-area noise and P3 sanity.
    g++ -std=c++17 -O2 -I../../app/src/main/cpp engine_test.cpp ../../app/src/main/cpp/e70_core.cpp -o t -lpthread && ./t
