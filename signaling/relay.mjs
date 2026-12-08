import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import { WebSocket, WebSocketServer } from "ws";
import { hostedIce } from "./hosted-ice.mjs";

const id = /^[A-Za-z0-9_-]{22}$/;
const nonce = /^[A-Za-z0-9_-]{16}$/;
const body = /^[A-Za-z0-9_-]{22,32767}$/;
const maxMessage = 32768;

export function createRelay({ iceFor = hostedIce({}) } = {}) {
    const server = createServer((request, response) => {
        response.writeHead(request.url === "/health" ? 200 : 404);
        response.end();
    });
    const sockets = new WebSocketServer({
        server,
        path: "/signal",
        maxPayload: maxMessage,
        perMessageDeflate: false,
    });
    const members = new Map();

    function send(socket, event) {
        if (socket.readyState !== WebSocket.OPEN) return;
        if (socket.bufferedAmount > maxMessage * 8) {
            socket.terminate();
            return;
        }
        socket.send(JSON.stringify(event));
    }

    function sendIce(socket, member, type) {
        const config =
            member.profile === "ride" ? iceFor(member.id) : { iceServers: [] };
        member.iceExpiresAt = config.expiresAtMs;
        send(
            socket,
            config.iceServers.length
                ? { type, iceServers: config.iceServers }
                : { type },
        );
    }

    sockets.on("connection", (socket) => {
        if (sockets.clients.size > 256) {
            socket.close(1008, "server full");
            return;
        }
        let alive = true;
        let rateStart = Date.now();
        let frames = 0;
        const joinTimeout = setTimeout(() => {
            if (!members.has(socket)) socket.close(1008, "join timeout");
        }, 10000);
        const heartbeat = setInterval(() => {
            if (!alive) {
                socket.terminate();
                return;
            }
            alive = false;
            socket.ping();
            const member = members.get(socket);
            if (
                member?.iceExpiresAt &&
                member.iceExpiresAt - Date.now() < 5 * 60_000
            ) {
                sendIce(socket, member, "ice_config");
            }
        }, 15000);
        socket.on("pong", () => {
            alive = true;
        });
        socket.on("error", () => socket.terminate());

        socket.on("message", (buffer, binary) => {
            if (Date.now() - rateStart > 10000) {
                rateStart = Date.now();
                frames = 0;
            }
            if (
                ++frames > (members.get(socket)?.profile === "ride" ? 720 : 180)
            ) {
                socket.close(1008, "rate limit");
                return;
            }
            if (binary) return;
            let event;
            try {
                event = JSON.parse(buffer.toString("utf8"));
            } catch {
                return;
            }
            if (event?.type === "join" && !members.has(socket)) {
                const { room, id: peerId, profile = "legacy" } = event;
                if (
                    !["legacy", "ride"].includes(profile) ||
                    typeof room !== "string" ||
                    !id.test(room) ||
                    typeof peerId !== "string" ||
                    !id.test(peerId)
                ) {
                    socket.close(1008, "invalid join");
                    return;
                }
                const roomKey = `${profile}:${room}`;
                const sameRoom = [...members.values()].filter(
                    (member) => member.room === roomKey,
                );
                if (sameRoom.some((member) => member.id === peerId)) {
                    socket.close(1008, "duplicate id");
                    return;
                }
                if (sameRoom.length >= (profile === "ride" ? 16 : 4)) {
                    send(socket, { type: "error", code: "room_full" });
                    return;
                }
                const member = { room: roomKey, id: peerId, profile };
                members.set(socket, member);
                clearTimeout(joinTimeout);
                sendIce(socket, member, "joined");
                return;
            }

            const member = members.get(socket);
            if (!member || event?.type !== "signal") return;
            const { from, to, nonce: iv, body: sealed } = event;
            if (
                from !== member.id ||
                typeof to !== "string" ||
                (to !== "*" && !id.test(to)) ||
                typeof iv !== "string" ||
                !nonce.test(iv) ||
                typeof sealed !== "string" ||
                !body.test(sealed)
            )
                return;
            for (const [other, destination] of members) {
                if (
                    other !== socket &&
                    destination.room === member.room &&
                    (to === "*" || to === destination.id)
                ) {
                    send(other, {
                        type: "signal",
                        from,
                        to,
                        nonce: iv,
                        body: sealed,
                    });
                }
            }
        });

        socket.on("close", () => {
            clearTimeout(joinTimeout);
            clearInterval(heartbeat);
            const member = members.get(socket);
            members.delete(socket);
            if (!member) return;
            for (const [other, destination] of members) {
                if (destination.room === member.room)
                    send(other, { type: "left", id: member.id });
            }
        });
    });

    return server;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
    const port = Number(process.env.PORT ?? 8765);
    const bind = process.env.SIGNAL_BIND_HOST ?? "127.0.0.1";
    createRelay({ iceFor: hostedIce(process.env) }).listen(port, bind, () =>
        console.log(`Signal relay listening on port ${port}`),
    );
}
