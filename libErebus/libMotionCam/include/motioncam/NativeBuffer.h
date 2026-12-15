#ifndef NativeBuffer_h
#define NativeBuffer_h

#include <vector>
#include <stdint.h>
#include <cstring>
#include <memory>

namespace motioncam {
    class NativeBuffer {
    public:
        NativeBuffer() : mValidStart{0}, mValidEnd{0} {
            
        }
        virtual ~NativeBuffer() {}

        virtual uint8_t* lock(bool write) = 0;
        virtual void unlock() = 0;
        virtual uint64_t nativeHandle() = 0;
        virtual size_t len() = 0;
        virtual void allocate(size_t len) = 0;
        virtual const std::vector<uint8_t>& hostData() = 0;
        virtual void copyHostData(const std::vector<uint8_t>& data) = 0;
        virtual void release() = 0;
        virtual std::unique_ptr<NativeBuffer> clone() = 0;
        virtual void shrink(size_t newSize) = 0;
        
        void setValidRange(size_t start, size_t end) {
            mValidStart = start;
            mValidEnd = end;
        }
        
        void getValidRange(size_t& outStart, size_t& outEnd) {
            if(mValidStart == mValidEnd) {
                outStart = 0;
                outEnd = len();
            }
            else {
                outStart = mValidStart;
                outEnd = mValidEnd;
            }
        }
        
    private:
        size_t mValidStart;
        size_t mValidEnd;
    };

    class NativeHostBuffer : public NativeBuffer {
    public:
        NativeHostBuffer() = default;

        NativeHostBuffer(size_t length) {
            allocate(length);
        }

        NativeHostBuffer(const std::vector<uint8_t>& other) {
            copyHostData(other);
        }

        NativeHostBuffer(const uint8_t* other, size_t len) {
            allocate(len);
            if (other && len > 0 && mOwned) {
                std::memcpy(mOwned.get(), other, len);
            }
        }

        std::unique_ptr<NativeBuffer> clone() override {
            return std::unique_ptr<NativeHostBuffer>(new NativeHostBuffer(mOwned.get(), mLen));
        }

        uint8_t* lock(bool write) override {
            return mOwned.get();
        }
        
        void unlock() override {
        }
        
        uint64_t nativeHandle() override {
            return 0;
        }
        
        size_t len() override {
            return mLen;
        }
        
        void allocate(size_t len) override {
            // Uninitialized allocation + capacity preservation avoids OS page-fault & memset(0) stalls on switch
            if (len > mCapacity) {
                mOwned.reset(len > 0 ? new uint8_t[len] : nullptr);
                mCapacity = len;
            }
            mLen = len;
            setValidRange(0, 0);
        }
        
        const std::vector<uint8_t>& hostData() override {
            if (mLen > 0 && mOwned) {
                mLegacyHost.assign(mOwned.get(), mOwned.get() + mLen);
            } else {
                mLegacyHost.clear();
            }
            return mLegacyHost;
        }
        
        void copyHostData(const std::vector<uint8_t>& other) override {
            allocate(other.size());
            if (!other.empty() && mOwned) {
                std::memcpy(mOwned.get(), other.data(), other.size());
            }
        }
        
        void release() override {
            mOwned.reset();
            mLen = 0;
            mCapacity = 0;
            mLegacyHost.clear();
            mLegacyHost.shrink_to_fit();
        }

        void shrink(size_t newSize) override {
            if (newSize <= mCapacity) {
                mLen = newSize;
            } else {
                allocate(newSize);
            }
        }

    private:
        std::unique_ptr<uint8_t[]> mOwned;
        size_t mLen = 0;
        size_t mCapacity = 0;
        std::vector<uint8_t> mLegacyHost;
    };

} // namespace motioncam

#endif /* NativeBuffer_h */
