import { once } from "node:events";
import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";
import { test } from "node:test";
import { WebSocket } from "ws";
import { createRelay } from "./relay.mjs";

const makeId = () => randomBytes(16).toString("base64url");

for (const [profile, limit] of [
    ["legacy", 4],
    ["ride", 16],
]) {
    test(
        `${profile}: ${limit} seats, room isolation, forwarding and rejoin`,
        { timeout: 5000 },
        async (context) => {
            const relay = createRelay().listen(0, "127.0.0.1");
            await once(relay, "listening");
            const clients = [];
            context.after(async () => {
                for (const { socket } of clients) socket.terminate();
                await new Promise((resolve, reject) =>
                    relay.close((cause) => (cause ? reject(cause) : resolve())),
                );
            });
            const room = makeId();
            const endpoint = `ws://127.0.0.1:${relay.address().port}/signal`;

            async function join(targetRoom = room, targetProfile = profile) {
                const socket = new WebSocket(endpoint);
                const id = makeId();
                const recorded = [];
                const client = { socket, id, recorded };
                clients.push(client);
                socket.on("message", (frame) =>
                    recorded.push(JSON.parse(frame)),
                );
                await once(socket, "open");
                const response = once(socket, "message");
                socket.send(
                    JSON.stringify({
                        type: "join",
                        room: targetRoom,
                        profile: targetProfile,
                        id,
                    }),
                );
                return { ...client, response: JSON.parse((await response)[0]) };
            }

            const group = [];
            for (let index = 0; index < limit; index++) {
                const client = await join();
                assert.deepEqual(client.response, { type: "joined" });
                group.push(client);
            }
            const [sender, receiver, listener, fourth] = group;
            const rejected = await join();
            assert.deepEqual(rejected.response, {
                type: "error",
                code: "room_full",
            });
            const outsider = await join(makeId());
            const otherProfile = await join(
                room,
                profile === "ride" ? "legacy" : "ride",
            );
            assert.equal(otherProfile.response.type, "joined");
            const frame = {
                type: "signal",
                from: sender.id,
                to: receiver.id,
                nonce: randomBytes(12).toString("base64url"),
                body: randomBytes(32).toString("base64url"),
            };
            const delivery = once(receiver.socket, "message");
            sender.socket.send(JSON.stringify({ ...frame, from: listener.id }));
            sender.socket.send(JSON.stringify(frame));
            assert.deepEqual(JSON.parse((await delivery)[0]), frame);
            const broadcast = { ...frame, to: "*" };
            const receiving = once(listener.socket, "message");
            const receivingFourth = once(fourth.socket, "message");
            sender.socket.send(JSON.stringify(broadcast));
            assert.deepEqual(JSON.parse((await receiving)[0]), broadcast);
            assert.deepEqual(JSON.parse((await receivingFourth)[0]), broadcast);
            const leftEvent = once(fourth.socket, "message");
            listener.socket.close();
            assert.deepEqual(JSON.parse((await leftEvent)[0]), {
                type: "left",
                id: listener.id,
            });
            assert.equal(outsider.recorded.length, 1);
            assert.equal(otherProfile.recorded.length, 1);
            assert.equal(
                receiver.recorded.filter((event) => event.type === "signal")
                    .length,
                2,
            );
            assert.deepEqual((await join()).response, { type: "joined" });
        },
    );
}
