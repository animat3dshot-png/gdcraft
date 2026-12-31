#include <windows.h>
#include <winsock.h>
#pragma comment(lib, "ws2_32.lib")

#include <Geode/Geode.hpp>
#include <Geode/modify/PlayLayer.hpp>
#include <chrono>
#include <string>

using namespace geode::prelude;

static void sendUdp(std::string const& msg) {
    static SOCKET sock = [] {
        WSADATA data;
        WSAStartup(MAKEWORD(2, 2), &data);
        return socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    }();
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(25599);
    addr.sin_addr.s_addr = inet_addr("127.0.0.1");
    sendto(sock, msg.data(), (int)msg.size(), 0, (sockaddr*)&addr, sizeof(addr));
}

// s = solid, h = hazard, p = pad, r = ring, g = portal
static char kind(GameObjectType t) {
    switch (t) {
        case GameObjectType::Solid:
        case GameObjectType::Slope: return 's';
        case GameObjectType::Hazard:
        case GameObjectType::AnimatedHazard: return 'h';
        case GameObjectType::YellowJumpPad:
        case GameObjectType::PinkJumpPad:
        case GameObjectType::RedJumpPad: return 'p';
        case GameObjectType::YellowJumpRing:
        case GameObjectType::PinkJumpRing:
        case GameObjectType::RedJumpRing: return 'r';
        case GameObjectType::ShipPortal:
        case GameObjectType::CubePortal: return 'g';
        default: return 0;
    }
}

static bool minecraftFocused() {
    char title[64]{};
    GetWindowTextA(GetForegroundWindow(), title, sizeof(title));
    return std::string(title).starts_with("Minecraft");
}

class $modify(PlayLayer) {
    struct Fields {
        std::chrono::steady_clock::time_point last{};
        bool needLevel = true;
        bool held = false;
    };

    void sendLevel() {
        sendUdp("S");
        std::string chunk = "O";
        for (unsigned i = 0; i < m_objects->count(); i++) {
            auto obj = static_cast<GameObject*>(m_objects->objectAtIndex(i));
            char k = kind(obj->m_objectType);
            if (!k) continue;
            auto pos = obj->getPosition();
            chunk += fmt::format(" {:.0f},{:.0f},{}", pos.x, pos.y, k);
            if (chunk.size() > 1200) {
                sendUdp(chunk);
                chunk = "O";
            }
        }
        if (chunk.size() > 1) sendUdp(chunk);
        sendUdp("E");
    }

    // Do not pause when the player switches to another window (Minecraft)
    void pauseGame(bool unfocused) {
        DWORD pid = 0;
        GetWindowThreadProcessId(GetForegroundWindow(), &pid);
        if (pid != GetCurrentProcessId()) return;
        PlayLayer::pauseGame(unfocused);
    }

    void resetLevel() {
        PlayLayer::resetLevel();
        m_fields->needLevel = true;
        m_fields->held = false;
    }

    // Space, Up or left click in the Minecraft window = jump in GD
    void readMinecraftInput() {
        bool down = minecraftFocused() &&
            ((GetAsyncKeyState(VK_SPACE) | GetAsyncKeyState(VK_UP) | GetAsyncKeyState(VK_LBUTTON)) & 0x8000);
        if (down == m_fields->held) return;
        m_fields->held = down;
        this->handleButton(down, static_cast<int>(PlayerButton::Jump), true);
    }

    void postUpdate(float dt) {
        readMinecraftInput();
        PlayLayer::postUpdate(dt);
        if (!m_player1 || !m_objects) return;
        auto now = std::chrono::steady_clock::now();
        if (now - m_fields->last < std::chrono::milliseconds(45)) return;
        m_fields->last = now;
        if (m_fields->needLevel) {
            m_fields->needLevel = false;
            sendLevel();
        }
        auto pos = m_player1->getPosition();
        sendUdp(fmt::format("P {:.1f} {:.1f} {}", pos.x, pos.y, m_player1->m_isDead ? 1 : 0));
    }
};
