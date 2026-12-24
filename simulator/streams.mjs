import http from "node:http";
import { randomUUID } from "node:crypto";
import { mkdir, writeFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";

const port = Number(process.env.TOMATO_STREAM_PORT || 8080);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error("Invalid local port");
const base = "http://127.0.0.1:" + port + "/api";
const target = Number(process.argv[2] || 2000);
if (!Number.isInteger(target) || target < 1 || target > 2000) throw Error("Expected 1–2000 streams");
const distinct = process.argv[3] === "--distinct";
const customers = distinct ? Math.min(target, 100) : 10;
const orders = [];
const requests = [];
const errors = [];
const live = new Set();
const heartbeats = new Set();
const cancelled = new Set();
let snapshots = 0;
let peak = 0;
let ending = false;

async function post(path, data, token) {
    const headers = {"Content-Type":"application/json", "Idempotency-Key":randomUUID()};
    if (token) headers.Authorization = "Bearer " + token;
    const response = await fetch(base + path, {method:"POST", headers, body:JSON.stringify(data)});
    if (!response.ok) throw Error(path + " HTTP " + response.status);
    const body = await response.text();
    return body && JSON.parse(body);
}

function subscribe(index) {
    const {id, token} = orders[index % orders.length];
    const request = http.get(base + "/orders/" + id + "/track", {
        agent:false, headers:{Authorization:"Bearer " + token, Accept:"text/event-stream"}
    }, response => {
        if (response.statusCode !== 200) {
            errors.push("HTTP " + response.statusCode);
            response.resume();
            return;
        }
        let buffer = "";
        response.setEncoding("utf8");
        response.on("data", chunk => {
            buffer += chunk;
            const events = buffer.split("\n\n");
            buffer = events.pop();
            for (const frame of events) {
                if (frame.startsWith(": heartbeat")) {
                    heartbeats.add(index);
                    continue;
                }
                try {
                    const [event, data] = frame.split("\n");
                    const payload = JSON.parse(data.slice(6));
                    if (payload.order_id !== id) throw Error("Wrong order on stream");
                    if (event === "event: snapshot") {
                        live.add(index);
                        snapshots++;
                        peak = Math.max(peak, live.size);
                    }
                    if (event === "event: order_status" && payload.status === "CANCELLED") cancelled.add(index);
                } catch (error) { errors.push(error.message); }
            }
        });
        response.on("error", error => { if (!ending) errors.push(error.message); });
        response.on("close", () => live.delete(index));
    });
    request.on("error", error => { if (!ending) errors.push(error.message); });
    requests.push(request);
}

async function waitFor(condition, seconds) {
    const until = Date.now() + seconds * 1000;
    while (!condition() && Date.now() < until) await delay(250);
}

const actors = await post("/eval/actors", {riders:0, customers, restaurants:1,
    near:{lat:13.08,lng:80.27}, rider_capacity:1});
const shop = actors.restaurants[0];
try {
    for (let i=0; i<(distinct ? target : Math.min(target,100)); i++) {
        const {token} = actors.customers[i%customers];
        const order = await post("/orders", {restaurant_id:shop.id, items:[{item_id:shop.item_id,quantity:1}],
            destination:{address:"Stream test",latitude:13.09,longitude:80.28}},token);
        orders.push({id:order.id,token});
    }
    for (let i=0; i<target; i++) {
        subscribe(i);
        if (i%25 === 24) await delay(300);
    }
    await waitFor(() => snapshots === target, 25);
    console.log("Connected", live.size);
    await delay(15000);
} finally {
    for (const order of orders) {
        await post("/orders/"+order.id+"/status",{status:"CANCELLED",reason:"Stream test complete"},order.token)
            .catch(error => errors.push(error.message));
    }
    await waitFor(() => cancelled.size === snapshots, 20);
    ending = true;
    requests.forEach(request => request.destroy());
}
const passed = peak === target && heartbeats.size === target && cancelled.size === target && !errors.length;
const report = {target, orders:orders.length, customers, snapshots, peak, heartbeats:heartbeats.size,
    terminalEvents:cancelled.size, errorCount:errors.length, errors:errors.slice(0,10), passed};
await mkdir("reports",{recursive:true});
await writeFile("reports/streams-"+Date.now()+".json", JSON.stringify(report,null,2));
console.log(report);
process.exitCode = passed ? 0 : 1;
