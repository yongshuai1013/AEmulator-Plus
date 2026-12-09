package app.aemu.core

import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import app.aemu.core.BluetoothProtocol as P

class BtEmuTest {
    // ---- helpers --------------------------------------------------------------------------------------------------

    private val spp = BtUuid.parse(BtUuid.SPP)!!
    private val noHost = { BtHostAccess(null, BtHostStatus.NO_ADAPTER) }

    private fun backend(store: BtEmuStore = BtEmuStore(null), transport: MeshTransport? = null, slot: Int = 0, host: () -> BtHostAccess = noHost) =
        BtEmuBackend(store, slot, "VM $slot", host, transport, meshNames = { "mesh-$it" }, meshRetryMs = 30)

    /** A guest talking to a backend through the real session and wire protocol. */
    private class Guest(backend: BtBackend) {
        private val frames = LinkedBlockingQueue<P.Frame>()
        private val backlog = ArrayList<P.Frame>()
        val session = BluetoothSession(backend, { frames.put(it) })
        private var id = 1

        init { check(call(P.OP_HELLO, "BTP1".toByteArray() + byteArrayOf(P.VERSION.toByte())).first == P.OK) }

        fun call(op: Int, payload: ByteArray = ByteArray(0)): Pair<Int, BtReader> {
            val mine = id++
            session.handle(P.Frame(op, mine, payload))
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline) {
                backlog.firstOrNull { it.op == P.OP_RESP && it.id == mine }?.let { backlog.remove(it); return reply(it) }
                val f = frames.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (f.op == P.OP_RESP && f.id == mine) return reply(f)
                backlog += f
            }
            fail("no reply to op 0x${op.toString(16)}"); throw IllegalStateException()
        }

        private fun reply(f: P.Frame): Pair<Int, BtReader> { val r = BtReader(f.payload); return r.i32() to r }

        fun event(op: Int, timeoutMs: Long = 5000, accept: (BtReader) -> Boolean = { true }): BtReader {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val hit = backlog.firstOrNull { it.op == op && accept(BtReader(it.payload)) }
                if (hit != null) { backlog.remove(hit); return BtReader(hit.payload) }
                val f = frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
                backlog += f
            }
            fail("no event 0x${op.toString(16)}"); throw IllegalStateException()
        }

        fun noEvent(op: Int, waitMs: Long = 400, accept: (BtReader) -> Boolean = { true }): Boolean = try { event(op, waitMs, accept); false } catch (_: AssertionError) { true }

        fun connectGatt(address: String): Int {
            val (st, r) = call(P.OP_GATT_OPEN, BtWriter().string(address).build())
            assertEquals(P.OK, st)
            val conn = r.u32().toInt()
            val up = event(P.EV_GATT_STATE) { it.u32().toInt() == conn }; up.u32()
            return conn.also { assertEquals(1, up.u8()) }
        }

        fun services(conn: Int): List<BtGattAttr> {
            assertEquals(P.OK, call(P.OP_GATT_DISCOVER, BtWriter().u32(conn.toLong()).build()).first)
            val r = event(P.EV_GATT_SERVICES) { it.u32().toInt() == conn }; r.u32()
            assertEquals(0, r.i32())
            return List(r.u16()) { BtGattAttr(r.u16(), r.u8(), r.uuid(), r.u16(), r.u32().toInt()) }
        }
    }

    /** In-memory stand-in for the abstract sockets between VM processes. */
    private class MemTransport : MeshTransport {
        private class Chan { val q = LinkedBlockingQueue<Int>() }
        private class Stream(private val inbound: Chan, private val outbound: Chan) : MeshStream {
            @Volatile private var closed = false
            override val input = object : InputStream() {
                override fun read(): Int { val v = inbound.q.take(); if (v < 0) inbound.q.put(-1); return v }
            }
            override val output = object : OutputStream() {
                override fun write(b: Int) { if (closed) throw java.io.IOException("closed"); outbound.q.put(b and 255) }
            }
            override fun close() { closed = true; outbound.q.put(-1); inbound.q.put(-1) }
        }
        private class Server(val queue: LinkedBlockingQueue<MeshStream>) : MeshServer {
            override fun accept(): MeshStream? = try { queue.take().takeIf { it !== POISON } } catch (_: InterruptedException) { null }
            override fun close() { queue.put(POISON) }
        }
        private val servers = ConcurrentHashMap<String, LinkedBlockingQueue<MeshStream>>()
        override fun listen(name: String): MeshServer = Server(LinkedBlockingQueue<MeshStream>().also { servers[name] = it })
        override fun connect(name: String): MeshStream? {
            val q = servers[name] ?: return null
            val a = Chan(); val b = Chan()
            q.put(Stream(a, b))
            return Stream(b, a)
        }
        companion object { val POISON: MeshStream = object : MeshStream { override val input get() = throw UnsupportedOperationException(); override val output get() = throw UnsupportedOperationException(); override fun close() {} } }
    }

    private fun waitFor(what: String, ms: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        fail("timed out waiting for $what")
    }

    private fun fastLe(name: String = "Sensor", address: String = "02:00:00:00:00:01", id: String = "d1") = FakeDevice(id, name, address, BtEmuKind.LE, connectDelayMs = 0,
        services = listOf(FakeService(BtUuid.short(0x180F), listOf(
            FakeCharacteristic(BtUuid.short(0x2A19), BtProps.READ or BtProps.NOTIFY, byteArrayOf(50), pattern = NotifyPattern.COUNTER, intervalMs = 50, patternSize = 1)))))

    // ---- value types ----------------------------------------------------------------------------------------------

    @Test fun hexAndUuidParsing() {
        assertArrayEquals(byteArrayOf(0x0A, 0xFF.toByte()), BtHex.parse("0a ff"))
        assertArrayEquals(byteArrayOf(0x0A, 0xFF.toByte()), BtHex.parse("0x0A,0xFF"))
        assertArrayEquals(byteArrayOf(0x0A, 0xFF.toByte()), BtHex.parse("0a:ff"))
        assertEquals(0, BtHex.parse("")!!.size)
        assertNull(BtHex.parse("abc")); assertNull(BtHex.parse("zz"))
        assertEquals("0A FF", BtHex.format(byteArrayOf(10, -1)))
        assertEquals(UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb"), BtUuid.parse("180D"))
        assertEquals(UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb"), BtUuid.parse("0x180d"))
        assertEquals(UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"), BtUuid.parse("6E400001B5A3F393E0A9E50E24DCCA9E"))
        assertNull(BtUuid.parse("12")); assertNull(BtUuid.parse("not a uuid at all"))
        assertEquals("180D", BtUuid.label(BtUuid.short(0x180D)))
    }

    @Test fun advertisementIsBuiltFromTheFieldsOrTakenVerbatim() {
        val d = FakeDevice("a", "Hi", "02:00:00:00:00:01", services = listOf(FakeService(BtUuid.short(0x180D))), txPower = -4,
            manufacturerId = 0x004C, manufacturerData = byteArrayOf(1, 2))
        val ad = d.advertisement()
        assertArrayEquals(byteArrayOf(2, 1, 6,  3, 9, 'H'.code.toByte(), 'i'.code.toByte(),  2, 0x0A, -4,  3, 3, 0x0D, 0x18,  5, 0xFF.toByte(), 0x4C, 0, 1, 2), ad)
        val raw = byteArrayOf(5, 4, 3, 2, 1)
        assertArrayEquals(raw, d.copy(rawAdvertisement = raw).advertisement())
    }

    @Test fun gattIndexNumbersLikeTheHostBridgeAndAddsTheNotifyDescriptor() {
        val idx = GattIndex(fastLe())
        assertEquals(listOf(P.ATTR_SERVICE, P.ATTR_CHARACTERISTIC, P.ATTR_DESCRIPTOR), idx.attrs.map { it.kind })
        assertEquals(listOf(1, 2, 3), idx.attrs.map { it.id })
        assertEquals(listOf(0, 1, 2), idx.attrs.map { it.parent })
        assertEquals("2902", BtUuid.label(idx.attrs[2].uuid))
    }

    @Test fun jsonRoundTripKeepsEverythingTheGuestCanSee() {
        val rx = UUID.randomUUID(); val tx = UUID.randomUUID()
        val dev = FakeDevice("id1", "Thing", "02:11:22:33:44:55", BtEmuKind.DUAL, 0x240404, -71, 3, present = false, bonded = true, requirePairing = true,
            connectDelayMs = 120, failConnect = true, shareWithVms = true, txPower = -8, manufacturerId = 76, manufacturerData = byteArrayOf(9, 8),
            rawAdvertisement = byteArrayOf(2, 1, 6), maxMtu = 185,
            services = listOf(FakeService(UUID.randomUUID(), listOf(FakeCharacteristic(rx, BtProps.WRITE, byteArrayOf(1), listOf(FakeDescriptor(BtUuid.short(0x2901), byteArrayOf(65))),
                NotifyPattern.RANDOM, 250, 4, tx, listOf(SppRule(byteArrayOf(1), byteArrayOf(2)))), FakeCharacteristic(tx, BtProps.NOTIFY)))),
            spp = listOf(FakeSpp(spp, "Port", SppMode.RULES, listOf(SppRule(byteArrayOf(0x41), "ok".toByteArray())), byteArrayOf(7), 300)))
        val back = BtEmuJson.decode(BtEmuJson.encode(BtEmuState(listOf(dev), setOf("AA:BB:CC:DD:EE:FF"), false, "Name", "02:AA:AA:AA:AA:AA"))).let { s ->
            assertEquals(setOf("AA:BB:CC:DD:EE:FF"), s.exposedHost); assertFalse(s.peersEnabled); assertEquals("Name", s.adapterName); assertEquals("02:AA:AA:AA:AA:AA", s.adapterAddress)
            s.devices.single()
        }
        assertEquals("Thing", back.name); assertEquals(BtEmuKind.DUAL, back.kind); assertEquals(0x240404, back.deviceClass); assertEquals(-71, back.rssi)
        assertFalse(back.present); assertTrue(back.bonded); assertTrue(back.requirePairing); assertTrue(back.failConnect); assertTrue(back.shareWithVms)
        assertEquals(-8, back.txPower); assertEquals(76, back.manufacturerId); assertEquals(185, back.maxMtu)
        assertArrayEquals(byteArrayOf(2, 1, 6), back.rawAdvertisement)
        val c = back.services.single().characteristics[0]
        assertEquals(rx, c.uuid); assertEquals(NotifyPattern.RANDOM, c.pattern); assertEquals(250, c.intervalMs); assertEquals(4, c.patternSize); assertEquals(tx, c.reactTo)
        assertArrayEquals(byteArrayOf(2), c.rules.single().reply); assertArrayEquals(byteArrayOf(65), c.descriptors.single().value)
        val s = back.spp.single()
        assertEquals(SppMode.RULES, s.mode); assertEquals("Port", s.name); assertArrayEquals("ok".toByteArray(), s.rules.single().reply); assertEquals(300, s.intervalMs)
    }

    @Test fun brokenFilesFallBackInsteadOfBlockingTheVm() {
        val f = java.io.File.createTempFile("btemu", ".json")
        f.writeText("{ this is not json")
        assertEquals(0, BtEmuStore(f).state().devices.size)
        f.writeText("""{"v":1,"devices":[{"id":"x"},{"id":"y","address":"02:00:00:00:00:09","name":"Ok"}],"exposedHost":["nope","aa:bb:cc:dd:ee:ff"]}""")
        val s = BtEmuStore(f).state()
        assertEquals(listOf("Ok"), s.devices.map { it.name })
        assertEquals(setOf("AA:BB:CC:DD:EE:FF"), s.exposedHost)
        f.delete()
    }

    @Test fun storePersistsEveryChange() {
        val f = java.io.File.createTempFile("btemu", ".json")
        BtEmuStore(f).update { it.copy(devices = listOf(fastLe("Saved"))) }
        assertEquals("Saved", BtEmuStore(f).state().devices.single().name)
        f.delete()
    }

    // ---- fake devices through the real session --------------------------------------------------------------------

    @Test fun scanShowsPresentFakeDevicesWithTheirRecordAndSkipsAbsentOnes() {
        val store = BtEmuStore(null)
        store.update { it.copy(devices = listOf(fastLe("Here", "02:00:00:00:00:01", "a"), fastLe("Gone", "02:00:00:00:00:02", "b").copy(present = false))) }
        val b = backend(store); val g = Guest(b)
        assertEquals(P.OK, g.call(P.OP_SCAN_START, byteArrayOf(P.SCAN_LE.toByte())).first)
        val r = g.event(P.EV_SCAN_RESULT)
        assertEquals("02:00:00:00:00:01", r.string()); assertEquals("Here", r.string()); r.u16(); assertEquals(P.KIND_LE, r.u8()); r.u32()
        assertArrayEquals(store.state().devices[0].advertisement(), r.bytes(r.u16()))
        assertTrue(g.noEvent(P.EV_SCAN_RESULT) { it.string() == "02:00:00:00:00:02" })
        b.close()
    }

    @Test fun classicScanFindsClassicDevicesAndEndsByItself() {
        val store = BtEmuStore(null)
        store.update { it.copy(devices = listOf(FakeDevice("c", "Headset", "02:00:00:00:00:0C", BtEmuKind.CLASSIC, 0x240404))) }
        val b = BtEmuBackend(store, 0, "VM", noHost, null)
        val src = BtEmuFakeSource(store, { null }, scanSeconds = 1)
        val got = LinkedBlockingQueue<String>()
        src.startScan(true, false, object : BtScanListener {
            override fun onResult(device: BtDevice, rssi: Int, record: ByteArray) { got.put("${device.name}/${device.kind}/${device.deviceClass}") }
            override fun onDone() { got.put("done") }
        })
        assertEquals("Headset/${P.KIND_CLASSIC}/${0x240404}", got.poll(3, TimeUnit.SECONDS))
        assertEquals("done", generateSequence { got.poll(3, TimeUnit.SECONDS) }.first { it == "done" })
        src.close(); b.close()
    }

    @Test fun gattConnectDiscoverReadAndSubscribe() {
        val store = BtEmuStore(null)
        store.update { it.copy(devices = listOf(fastLe())) }
        val b = backend(store); val g = Guest(b)
        val conn = g.connectGatt("02:00:00:00:00:01")
        val attrs = g.services(conn)
        val ch = attrs.first { it.kind == P.ATTR_CHARACTERISTIC }; val cccd = attrs.first { it.kind == P.ATTR_DESCRIPTOR }
        assertEquals(P.OK, g.call(P.OP_GATT_READ, BtWriter().u32(conn.toLong()).u16(ch.id).build()).first)
        val r = g.event(P.EV_GATT_READ); r.u32(); r.u16(); assertEquals(0, r.i32()); assertArrayEquals(byteArrayOf(50), r.rest())
        // notifications flow only after the client enables them on the descriptor
        assertTrue(g.noEvent(P.EV_GATT_CHANGED, 200))
        assertEquals(P.OK, g.call(P.OP_GATT_WRITE, BtWriter().u32(conn.toLong()).u16(cccd.id).u8(P.WRITE_DEFAULT).bytes(byteArrayOf(1, 0)).build()).first)
        g.event(P.EV_GATT_WRITE)
        val n = g.event(P.EV_GATT_CHANGED); n.u32(); assertEquals(ch.id, n.u16()); assertArrayEquals(byteArrayOf(51), n.rest())
        val n2 = g.event(P.EV_GATT_CHANGED); n2.u32(); n2.u16(); assertArrayEquals(byteArrayOf(52), n2.rest())
        b.close()
    }

    @Test fun gattWriteRulesAnswerOnTheNotifyCharacteristic() {
        val tpl = BtEmuTemplates.all.first { it.key == "uart" }.build("u", "02:00:00:00:00:07").copy(connectDelayMs = 0)
        val rx = tpl.services[0].characteristics[0]
        val withRules = tpl.copy(services = listOf(FakeService(tpl.services[0].uuid, listOf(
            FakeCharacteristic(rx.uuid, rx.props, reactTo = rx.reactTo, rules = listOf(SppRule("PING".toByteArray(), "PONG".toByteArray()))), tpl.services[0].characteristics[1]))))
        val store = BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(withRules)) } }
        val b = backend(store); val g = Guest(b)
        val conn = g.connectGatt("02:00:00:00:00:07")
        val attrs = g.services(conn)
        val rxId = attrs.first { it.uuid == rx.uuid }.id
        val txCccd = attrs.last { it.kind == P.ATTR_DESCRIPTOR }.id
        g.call(P.OP_GATT_WRITE, BtWriter().u32(conn.toLong()).u16(txCccd).u8(P.WRITE_DEFAULT).bytes(byteArrayOf(1, 0)).build()); g.event(P.EV_GATT_WRITE)
        g.call(P.OP_GATT_WRITE, BtWriter().u32(conn.toLong()).u16(rxId).u8(P.WRITE_DEFAULT).bytes("PING".toByteArray()).build()); g.event(P.EV_GATT_WRITE)
        val n = g.event(P.EV_GATT_CHANGED); n.u32(); n.u16(); assertEquals("PONG", String(n.rest()))
        g.call(P.OP_GATT_WRITE, BtWriter().u32(conn.toLong()).u16(rxId).u8(P.WRITE_DEFAULT).bytes("other".toByteArray()).build()); g.event(P.EV_GATT_WRITE)
        assertTrue(g.noEvent(P.EV_GATT_CHANGED, 300))
        b.close()
    }

    @Test fun readingAWriteOnlyCharacteristicIsRefusedLikeARealDevice() {
        val dev = fastLe().copy(services = listOf(FakeService(BtUuid.short(0x1234), listOf(FakeCharacteristic(BtUuid.short(0x5678), BtProps.WRITE)))))
        val b = backend(BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(dev)) } }); val g = Guest(b)
        val conn = g.connectGatt("02:00:00:00:00:01")
        val id = g.services(conn).first { it.kind == P.ATTR_CHARACTERISTIC }.id
        g.call(P.OP_GATT_READ, BtWriter().u32(conn.toLong()).u16(id).build())
        val r = g.event(P.EV_GATT_READ); r.u32(); r.u16(); assertEquals(2, r.i32())
        b.close()
    }

    @Test fun failingDeviceRefusesTheConnection() {
        val b = backend(BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(fastLe().copy(failConnect = true))) } }); val g = Guest(b)
        val (st, r) = g.call(P.OP_GATT_OPEN, BtWriter().string("02:00:00:00:00:01").build())
        assertEquals(P.OK, st)
        val conn = r.u32()
        val ev = g.event(P.EV_GATT_STATE); assertEquals(conn, ev.u32()); assertEquals(0, ev.u8()); assertEquals(133, ev.i32())
        b.close()
    }

    @Test fun serialEchoAndRules() {
        val dev = FakeDevice("s", "Port", "02:00:00:00:00:05", BtEmuKind.CLASSIC, connectDelayMs = 0, spp = listOf(
            FakeSpp(spp, "Echo", SppMode.ECHO),
            FakeSpp(UUID.randomUUID().also { ruled = it }, "AT", SppMode.RULES, listOf(SppRule("AT".toByteArray(), "OK\r\n".toByteArray())))))
        val b = backend(BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(dev)) } }); val g = Guest(b)
        val (st, r) = g.call(P.OP_SPP_OPEN, BtWriter().string("02:00:00:00:00:05").uuid(spp).u8(0).build()); assertEquals(P.OK, st)
        val ch = r.u32()
        g.call(P.OP_SPP_WRITE, BtWriter().u32(ch).bytes("hello".toByteArray()).build())
        val d = g.event(P.EV_SPP_DATA); assertEquals(ch, d.u32()); assertEquals("hello", String(d.rest()))
        val (st2, r2) = g.call(P.OP_SPP_OPEN, BtWriter().string("02:00:00:00:00:05").uuid(ruled).u8(0).build()); assertEquals(P.OK, st2)
        val ch2 = r2.u32()
        g.call(P.OP_SPP_WRITE, BtWriter().u32(ch2).bytes("AT".toByteArray()).build())
        val d2 = g.event(P.EV_SPP_DATA) { it.u32() == ch2 }; d2.u32(); assertEquals("OK\r\n", String(d2.rest()))
        // a service the device does not have is refused
        assertEquals(P.ENOTCONN, g.call(P.OP_SPP_OPEN, BtWriter().string("02:00:00:00:00:05").uuid(UUID.randomUUID()).u8(0).build()).first)
        b.close()
    }
    private var ruled: UUID = UUID.randomUUID()

    @Test fun pairingReportsBondEventsAndRemembersTheBond() {
        val store = BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(fastLe().copy(requirePairing = true))) } }
        val b = backend(store); val g = Guest(b)
        b.attachEvents(object : BtEvents {
            override fun bondChanged(address: String, state: Int, previous: Int) { g.session.bondState(address, state, previous) }
            override fun adapterChanged(enabled: Boolean) {}
        })
        assertEquals(P.OK, g.call(P.OP_BOND_CREATE, BtWriter().string("02:00:00:00:00:01").build()).first)
        val a = g.event(P.EV_BOND_STATE); a.string(); assertEquals(11, a.u8())
        val c = g.event(P.EV_BOND_STATE); c.string(); assertEquals(12, c.u8())
        assertTrue(store.state().devices[0].bonded)
        assertEquals(P.EBUSY, g.call(P.OP_BOND_CREATE, BtWriter().string("02:00:00:00:00:01").build()).first)
        val list = g.call(P.OP_BONDED).second; assertEquals(1, list.u16())
        b.close()
    }

    @Test fun removingADeviceDropsItsConnections() {
        val store = BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(fastLe())) } }
        val b = backend(store); val g = Guest(b)
        val conn = g.connectGatt("02:00:00:00:00:01")
        store.update { it.copy(devices = emptyList()) }
        val ev = g.event(P.EV_GATT_STATE) { it.u32().toInt() == conn }; ev.u32(); assertEquals(0, ev.u8()); assertEquals(8, ev.i32())
        b.close()
    }

    @Test fun managerCanPushNotificationsAndCutTheLink() {
        val store = BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(fastLe().let { d -> d.copy(services = listOf(FakeService(d.services[0].uuid, listOf(
            FakeCharacteristic(d.services[0].characteristics[0].uuid, BtProps.NOTIFY))))) })) } }
        val b = backend(store); val g = Guest(b)
        val conn = g.connectGatt("02:00:00:00:00:01")
        val attrs = g.services(conn)
        val chUuid = attrs.first { it.kind == P.ATTR_CHARACTERISTIC }.uuid
        assertEquals(0, b.pushNotification("d1", chUuid, byteArrayOf(9)))           // nobody subscribed yet
        g.call(P.OP_GATT_WRITE, BtWriter().u32(conn.toLong()).u16(attrs.first { it.kind == P.ATTR_DESCRIPTOR }.id).u8(P.WRITE_DEFAULT).bytes(byteArrayOf(1, 0)).build()); g.event(P.EV_GATT_WRITE)
        assertEquals(1, b.pushNotification("d1", chUuid, byteArrayOf(9, 9)))
        val n = g.event(P.EV_GATT_CHANGED); n.u32(); n.u16(); assertArrayEquals(byteArrayOf(9, 9), n.rest())
        b.disconnectDevice("d1")
        val ev = g.event(P.EV_GATT_STATE) { it.u32().toInt() == conn }; ev.u32(); assertEquals(0, ev.u8()); assertEquals(19, ev.i32())
        b.close()
    }

    // ---- the phone: only what was put on the list -----------------------------------------------------------------

    private class FakePhone : BtBackend {
        override val classicSupported = true
        override val leSupported = true
        @Volatile var listener: BtScanListener? = null
        @Volatile var scanning = false
        override fun enabled() = true
        override fun adapterName() = "phone"
        override fun adapterAddress() = "02:00:00:00:00:00"
        override fun bonded() = listOf(BtDevice("AA:BB:CC:DD:EE:01", "Watch", P.KIND_LE), BtDevice("AA:BB:CC:DD:EE:02", "Car", P.KIND_CLASSIC))
        override fun startScan(classic: Boolean, le: Boolean, listener: BtScanListener): Int { this.listener = listener; scanning = true; return P.OK }
        override fun stopScan() { scanning = false }
        override fun openSpp(address: String, uuid: UUID, secure: Boolean, listener: BtSppListener, done: (Int, BtSppLink?) -> Unit) = done(P.EIO, null)
        override fun openGatt(address: String, listener: BtGattListener): BtGattLink? = null
    }

    @Test fun onlyListedPhoneDevicesReachTheGuest() {
        val phone = FakePhone()
        val store = BtEmuStore(null).also { s -> s.update { it.copy(exposedHost = setOf("AA:BB:CC:DD:EE:01")) } }
        val b = backend(store, host = { BtHostAccess(phone, BtHostStatus.READY) }); val g = Guest(b)
        // bonded list and visibility
        val bonded = g.call(P.OP_BONDED).second; assertEquals(1, bonded.u16()); assertEquals("AA:BB:CC:DD:EE:01", bonded.string())
        assertTrue(b.visible("AA:BB:CC:DD:EE:01")); assertFalse(b.visible("AA:BB:CC:DD:EE:02"))
        // scan
        g.call(P.OP_SCAN_START, byteArrayOf(3))
        waitFor("host scan started") { phone.scanning }
        phone.listener!!.onResult(BtDevice("AA:BB:CC:DD:EE:02", "Car", P.KIND_CLASSIC), -50, ByteArray(0))
        phone.listener!!.onResult(BtDevice("AA:BB:CC:DD:EE:01", "Watch", P.KIND_LE), -60, ByteArray(0))
        assertEquals("AA:BB:CC:DD:EE:01", g.event(P.EV_SCAN_RESULT).string())
        assertTrue(g.noEvent(P.EV_SCAN_RESULT) { it.string() == "AA:BB:CC:DD:EE:02" })
        // an unlisted device cannot be connected to or bonded, even if the guest knows its address
        assertEquals(P.ENODEV, g.call(P.OP_BOND_CREATE, BtWriter().string("AA:BB:CC:DD:EE:02").build()).first)
        // the phone's own pairings are never removed from the guest, listed or not
        assertEquals(P.ENODEV, g.call(P.OP_BOND_REMOVE, BtWriter().string("AA:BB:CC:DD:EE:01").build()).first)
        assertEquals(P.ENODEV, g.call(P.OP_BOND_REMOVE, BtWriter().string("AA:BB:CC:DD:EE:02").build()).first)
        assertEquals(1, g.call(P.OP_BONDED).second.u16())
        assertEquals(P.ENODEV, g.call(P.OP_SPP_OPEN, BtWriter().string("AA:BB:CC:DD:EE:02").uuid(spp).u8(0).build()).first)
        assertEquals(P.EIO, g.call(P.OP_GATT_OPEN, BtWriter().string("AA:BB:CC:DD:EE:02").build()).first)
        g.call(P.OP_SCAN_STOP)
        waitFor("host scan stopped") { !phone.scanning }
        b.close()
    }

    @Test fun managerHostListSeesEverythingAndSharesTheScanWithTheGuest() {
        val phone = FakePhone()
        val store = BtEmuStore(null).also { s -> s.update { it.copy(exposedHost = setOf("AA:BB:CC:DD:EE:01")) } }
        val b = backend(store, host = { BtHostAccess(phone, BtHostStatus.READY) })
        val seen = LinkedBlockingQueue<String>()
        val h = b.discoverHost { d, _ -> seen.put(d.address) }
        waitFor("host scan") { phone.scanning }
        val g = Guest(b); g.call(P.OP_SCAN_START, byteArrayOf(3))
        phone.listener!!.onResult(BtDevice("AA:BB:CC:DD:EE:09", "Random", P.KIND_LE), -80, ByteArray(0))
        assertEquals("AA:BB:CC:DD:EE:09", seen.poll(2, TimeUnit.SECONDS))
        assertTrue(g.noEvent(P.EV_SCAN_RESULT, 300) { it.string() == "AA:BB:CC:DD:EE:09" })
        g.call(P.OP_SCAN_STOP)
        assertTrue("the manager's list keeps the phone scan alive", phone.scanning)
        h.close(); waitFor("phone scan stopped") { !phone.scanning }
        b.close()
    }

    // ---- other VMs ------------------------------------------------------------------------------------------------

    @Test fun twoVmsFindEachOtherAndTalkOverSerial() {
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(transport = t, slot = 1)
        val ga = Guest(a); val gc = Guest(c)
        waitFor("VMs see each other") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        assertEquals(BtEmuAddress.forSlot(0), c.peerList().single().catalog.adapterAddress)

        gc.call(P.OP_SCAN_START, byteArrayOf(P.SCAN_CLASSIC.toByte()))
        val found = gc.event(P.EV_SCAN_RESULT); assertEquals(BtEmuAddress.forSlot(0), found.string()); assertEquals("AEmulator Bluetooth", found.string())
        gc.call(P.OP_SCAN_STOP)

        // VM 0's guest listens on a serial service, VM 1's guest connects to it
        val svc = UUID.randomUUID()
        val (ls, lr) = ga.call(P.OP_SPP_LISTEN, BtWriter().string("Chat").uuid(svc).u8(0).build()); assertEquals(P.OK, ls); val listenerId = lr.u32()
        val (os, or) = gc.call(P.OP_SPP_OPEN, BtWriter().string(BtEmuAddress.forSlot(0)).uuid(svc).u8(0).build()); assertEquals(P.OK, os)
        val clientCh = or.u32()
        val acc = ga.event(P.EV_SPP_ACCEPT); assertEquals(listenerId, acc.u32()); val serverCh = acc.u32(); assertEquals(BtEmuAddress.forSlot(1), acc.string())
        gc.call(P.OP_SPP_WRITE, BtWriter().u32(clientCh).bytes("ping".toByteArray()).build())
        val d1 = ga.event(P.EV_SPP_DATA); assertEquals(serverCh, d1.u32()); assertEquals("ping", String(d1.rest()))
        ga.call(P.OP_SPP_WRITE, BtWriter().u32(serverCh).bytes("pong".toByteArray()).build())
        val d2 = gc.event(P.EV_SPP_DATA); assertEquals(clientCh, d2.u32()); assertEquals("pong", String(d2.rest()))
        gc.call(P.OP_SPP_CLOSE, BtWriter().u32(clientCh).build())
        val closed = ga.event(P.EV_SPP_CLOSED); assertEquals(serverCh, closed.u32())
        // nobody listens on an unknown service
        assertNotEquals(P.OK, gc.call(P.OP_SPP_OPEN, BtWriter().string(BtEmuAddress.forSlot(0)).uuid(UUID.randomUUID()).u8(0).build()).first)
        a.close(); c.close()
    }

    @Test fun aSharedFakeDeviceIsReachableFromTheOtherVmOverGatt() {
        val t = MemTransport()
        val store0 = BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(fastLe().copy(shareWithVms = true))) } }
        val a = backend(store0, t, 0); val c = backend(transport = t, slot = 1)
        val gc = Guest(c)
        waitFor("shared device visible") { c.peerList().any { p -> p.catalog.devices.any { it.name == "Sensor" } } }
        gc.call(P.OP_SCAN_START, byteArrayOf(P.SCAN_LE.toByte()))
        gc.event(P.EV_SCAN_RESULT) { it.string() == "02:00:00:00:00:01" }
        val conn = gc.connectGatt("02:00:00:00:00:01")
        val attrs = gc.services(conn)
        val ch = attrs.first { it.kind == P.ATTR_CHARACTERISTIC }
        gc.call(P.OP_GATT_WRITE, BtWriter().u32(conn.toLong()).u16(attrs.first { it.kind == P.ATTR_DESCRIPTOR }.id).u8(P.WRITE_DEFAULT).bytes(byteArrayOf(1, 0)).build())
        gc.event(P.EV_GATT_WRITE)
        val n = gc.event(P.EV_GATT_CHANGED); n.u32(); assertEquals(ch.id, n.u16()); assertEquals(1, n.rest().size)
        // a device that is not shared stays private
        store0.update { s -> s.copy(devices = s.devices.map { it.copy(shareWithVms = false) }) }
        waitFor("device unshared") { c.peerList().none { p -> p.catalog.devices.any { it.name == "Sensor" } } }
        a.close(); c.close()
    }

    @Test fun whenAVmStopsItsLinksCloseAndItLeavesTheList() {
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(transport = t, slot = 1)
        val ga = Guest(a); val gc = Guest(c)
        waitFor("joined") { c.peerList().isNotEmpty() }
        val svc = UUID.randomUUID()
        ga.call(P.OP_SPP_LISTEN, BtWriter().string("x").uuid(svc).u8(0).build())
        val ch = gc.call(P.OP_SPP_OPEN, BtWriter().string(BtEmuAddress.forSlot(0)).uuid(svc).u8(0).build()).second.u32()
        a.close()
        assertEquals(ch, gc.event(P.EV_SPP_CLOSED).u32())
        waitFor("left") { c.peerList().isEmpty() }
        c.close()
    }

    /** Forward the backend's bond changes to a guest, the way the bridge does. */
    private fun wireBonds(b: BtEmuBackend, g: Guest) = b.attachEvents(object : BtEvents {
        override fun bondChanged(address: String, state: Int, previous: Int) { g.session.bondState(address, state, previous) }
        override fun adapterChanged(enabled: Boolean) {}
    })

    @Test fun aBondReachesBothSides() {
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(transport = t, slot = 1)
        val ga = Guest(a); val gc = Guest(c)
        wireBonds(a, ga); wireBonds(c, gc)
        waitFor("VMs see each other") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        val phone = BtEmuAddress.forSlot(0); val watch = BtEmuAddress.forSlot(1)

        assertEquals(P.OK, gc.call(P.OP_BOND_CREATE, BtWriter().string(phone).build()).first)
        // the one that paired goes bonding (11) then bonded (12) ...
        val s1 = gc.event(P.EV_BOND_STATE); assertEquals(phone, s1.string()); assertEquals(11, s1.u8())
        val s2 = gc.event(P.EV_BOND_STATE); assertEquals(phone, s2.string()); assertEquals(12, s2.u8()); assertEquals(11, s2.u8())
        // ... and so does the one that was paired with
        val r1 = ga.event(P.EV_BOND_STATE); assertEquals(watch, r1.string()); assertEquals(11, r1.u8()); assertEquals(10, r1.u8())
        val r2 = ga.event(P.EV_BOND_STATE); assertEquals(watch, r2.string()); assertEquals(12, r2.u8()); assertEquals(11, r2.u8())

        val onPhone = ga.call(P.OP_BONDED).second; assertEquals(1, onPhone.u16()); assertEquals(watch, onPhone.string())
        val onWatch = gc.call(P.OP_BONDED).second; assertEquals(1, onWatch.u16()); assertEquals(phone, onWatch.string())
        // pairing again is refused on both sides and does not repeat the events
        assertEquals(P.EBUSY, ga.call(P.OP_BOND_CREATE, BtWriter().string(watch).build()).first)
        assertTrue(ga.noEvent(P.EV_BOND_STATE))
        a.close(); c.close()
    }

    @Test fun aBondIsRepeatedWhenTheWatchRestarts() {
        val t = MemTransport()
        val phone = BtEmuAddress.forSlot(0); val watch = BtEmuAddress.forSlot(1)
        val a = backend(transport = t, slot = 0); var c = backend(transport = t, slot = 1)
        val ga = Guest(a); var gc = Guest(c)
        wireBonds(a, ga); wireBonds(c, gc)
        waitFor("joined") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        assertEquals(P.OK, ga.call(P.OP_BOND_CREATE, BtWriter().string(watch).build()).first)
        gc.event(P.EV_BOND_STATE) { it.string() == phone && it.u8() == 12 }
        ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 11 }; ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 12 }

        c.close()
        waitFor("watch left") { a.peerList().isEmpty() }
        // a watch whose Bluetooth settings were lost knows nothing (a kept file would keep the bond); it stays off the mesh until its guest is attached, so no event is missed
        val store = BtEmuStore(null).also { s -> s.update { it.copy(peersEnabled = false) } }
        c = backend(store, t, 1); gc = Guest(c); wireBonds(c, gc)
        assertEquals(0, gc.call(P.OP_BONDED).second.u16())
        store.update { it.copy(peersEnabled = true) }

        val s1 = gc.event(P.EV_BOND_STATE); assertEquals(phone, s1.string()); assertEquals(11, s1.u8())
        val s2 = gc.event(P.EV_BOND_STATE); assertEquals(phone, s2.string()); assertEquals(12, s2.u8())
        val list = gc.call(P.OP_BONDED).second; assertEquals(1, list.u16()); assertEquals(phone, list.string())
        // the phone had the bond all along and is not told about it a second time
        assertTrue(ga.noEvent(P.EV_BOND_STATE, 600) { it.string() == watch && it.u8() == 11 })
        a.close(); c.close()
    }

    @Test fun aBondIsSavedWithTheVmAndSurvivesARestart() {
        val file = java.io.File.createTempFile("btemu", ".json").also { it.deleteOnExit() }
        val phone = BtEmuAddress.forSlot(0)
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(BtEmuStore(file), t, 1)
        val gc = Guest(c)
        waitFor("joined") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        assertEquals(P.OK, gc.call(P.OP_BOND_CREATE, BtWriter().string(phone).build()).first)
        waitFor("saved") { file.readText().contains(phone) }
        assertEquals(listOf(phone), BtEmuStore(file).state().bondedPeers.keys.toList())
        // an unfinished removal is saved too
        assertEquals(setOf(phone), BtEmuJson.decode(BtEmuJson.encode(BtEmuState(pendingUnbond = setOf(phone)))).pendingUnbond)
        c.close(); a.close()

        // the watch comes back alone, from its file only: the phone is still listed as paired, and nothing is reported again
        val back = backend(BtEmuStore(file), null, 1); val gb = Guest(back)
        wireBonds(back, gb)
        val list = gb.call(P.OP_BONDED).second; assertEquals(1, list.u16()); assertEquals(phone, list.string())
        assertTrue(gb.noEvent(P.EV_BOND_STATE))
        back.close()
    }

    private fun Guest.remove(address: String) = call(P.OP_BOND_REMOVE, BtWriter().string(address).build()).first

    @Test fun removingAFakeDevicesBondUnpairsIt() {
        val store = BtEmuStore(null).also { s -> s.update { it.copy(devices = listOf(fastLe().copy(bonded = true))) } }
        val b = backend(store); val g = Guest(b); wireBonds(b, g)
        assertEquals(1, g.call(P.OP_BONDED).second.u16())
        assertEquals(P.OK, g.remove("02:00:00:00:00:01"))
        val ev = g.event(P.EV_BOND_STATE); assertEquals("02:00:00:00:00:01", ev.string()); assertEquals(10, ev.u8()); assertEquals(12, ev.u8())
        assertFalse(store.state().devices[0].bonded)
        assertEquals(0, g.call(P.OP_BONDED).second.u16())
        assertEquals(P.ENOENT, g.remove("02:00:00:00:00:01"))          // nothing left to remove
        assertEquals(P.ENODEV, g.remove("02:00:00:00:00:77"))          // unknown address
        assertEquals(P.EINVAL, g.call(P.OP_BOND_REMOVE, BtWriter().string("nope").build()).first)
        b.close()
    }

    @Test fun anUnbondReachesBothSidesAndStaysGone() {
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(transport = t, slot = 1)
        val ga = Guest(a); val gc = Guest(c); wireBonds(a, ga); wireBonds(c, gc)
        waitFor("joined") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        val phone = BtEmuAddress.forSlot(0); val watch = BtEmuAddress.forSlot(1)
        assertEquals(P.OK, gc.call(P.OP_BOND_CREATE, BtWriter().string(phone).build()).first)
        ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 12 }; gc.event(P.EV_BOND_STATE) { it.string() == phone && it.u8() == 12 }

        assertEquals(P.OK, ga.remove(watch))
        val s = ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 10 }; assertEquals(12, s.u8())
        val r = gc.event(P.EV_BOND_STATE) { it.string() == phone && it.u8() == 10 }; assertEquals(12, r.u8())
        assertEquals(0, ga.call(P.OP_BONDED).second.u16()); assertEquals(0, gc.call(P.OP_BONDED).second.u16())
        waitFor("removal confirmed") { a.store.state().pendingUnbond.isEmpty() }
        assertEquals(P.ENOENT, ga.remove(watch)); assertEquals(P.ENOENT, gc.remove(phone))
        // pairing again works, and the other side can be the one to remove it
        assertEquals(P.OK, ga.call(P.OP_BOND_CREATE, BtWriter().string(watch).build()).first)
        gc.event(P.EV_BOND_STATE) { it.string() == phone && it.u8() == 12 }
        assertEquals(P.OK, gc.remove(phone))
        ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 10 }
        a.close(); c.close()
    }

    @Test fun anUnbondWhileThePeerIsAwayIsDeliveredWhenItReturns() {
        val t = MemTransport()
        val phone = BtEmuAddress.forSlot(0); val watch = BtEmuAddress.forSlot(1)
        val watchStore = BtEmuStore(null)             // stands for the watch's settings file, which outlives the VM
        val a = backend(transport = t, slot = 0); var c = backend(watchStore, t, 1)
        val ga = Guest(a); var gc = Guest(c); wireBonds(a, ga); wireBonds(c, gc)
        waitFor("joined") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        assertEquals(P.OK, ga.call(P.OP_BOND_CREATE, BtWriter().string(watch).build()).first)
        gc.event(P.EV_BOND_STATE) { it.string() == phone && it.u8() == 12 }
        ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 12 }

        c.close()
        waitFor("watch left") { a.peerList().isEmpty() }
        assertEquals(P.OK, ga.remove(watch))
        ga.event(P.EV_BOND_STATE) { it.string() == watch && it.u8() == 10 }
        assertEquals(setOf(watch), a.store.state().pendingUnbond)       // nobody to tell yet
        assertEquals(1, watchStore.state().bondedPeers.size)

        // the watch returns still believing in the pairing; its repeated bond must not bring it back
        watchStore.update { it.copy(peersEnabled = false) }
        c = backend(watchStore, t, 1); gc = Guest(c); wireBonds(c, gc)
        assertEquals(1, gc.call(P.OP_BONDED).second.u16())
        watchStore.update { it.copy(peersEnabled = true) }
        val gone = gc.event(P.EV_BOND_STATE) { it.string() == phone && it.u8() == 10 }; assertEquals(12, gone.u8())
        waitFor("watch unbonded") { watchStore.state().bondedPeers.isEmpty() }
        waitFor("phone told") { a.store.state().pendingUnbond.isEmpty() }
        assertEquals(0, ga.call(P.OP_BONDED).second.u16())
        assertTrue(ga.noEvent(P.EV_BOND_STATE, 600) { it.string() == watch && it.u8() == 12 })
        a.close(); c.close()
    }

    @Test fun anIncomingConnectionFallsThroughToOlderListeners() {
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(transport = t, slot = 1)
        val gc = Guest(c)
        waitFor("joined") { a.peerList().isNotEmpty() && c.peerList().isNotEmpty() }
        val svc = UUID.randomUUID()
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val received = LinkedBlockingQueue<String>()
        class Listener(val name: String, @Volatile var accept: Boolean) : BtAcceptListener {
            override fun onAccepted(address: String, conn: BtAcceptedSpp) {
                order += name
                if (!accept) { conn.reject(); return }
                conn.link(object : BtSppListener {
                    override fun onData(data: ByteArray) { received.put("$name:" + String(data)) }
                    override fun onClosed(reason: Int) {}
                })
                conn.begin()
            }
        }
        val older = Listener("older", true); val newer = Listener("newer", true)
        a.listenSpp("Chat", svc, false, older)!!; a.listenSpp("Chat", svc, false, newer)!!

        // both would take it: the newest one gets it
        val ch1 = gc.call(P.OP_SPP_OPEN, BtWriter().string(BtEmuAddress.forSlot(0)).uuid(svc).u8(0).build()).also { assertEquals(P.OK, it.first) }.second.u32()
        gc.call(P.OP_SPP_WRITE, BtWriter().u32(ch1).bytes("one".toByteArray()).build())
        assertEquals("newer:one", received.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf("newer"), order.toList())

        // the newest is stale and turns it down: the older one still gets the connection
        order.clear(); newer.accept = false
        val (st, r) = gc.call(P.OP_SPP_OPEN, BtWriter().string(BtEmuAddress.forSlot(0)).uuid(svc).u8(0).build())
        assertEquals(P.OK, st)
        gc.call(P.OP_SPP_WRITE, BtWriter().u32(r.u32()).bytes("two".toByteArray()).build())
        assertEquals("older:two", received.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf("newer", "older"), order.toList())

        // nobody takes it: the opener is told it failed
        order.clear(); older.accept = false
        assertNotEquals(P.OK, gc.call(P.OP_SPP_OPEN, BtWriter().string(BtEmuAddress.forSlot(0)).uuid(svc).u8(0).build()).first)
        assertEquals(listOf("newer", "older"), order.toList())
        a.close(); c.close()
    }

    @Test fun peersCanBeSwitchedOff() {
        val t = MemTransport()
        val a = backend(transport = t, slot = 0); val c = backend(transport = t, slot = 1)
        waitFor("joined") { c.peerList().isNotEmpty() }
        c.store.update { it.copy(peersEnabled = false) }
        assertTrue(c.peerList().isEmpty())
        val g = Guest(c); g.call(P.OP_SCAN_START, byteArrayOf(3))
        assertTrue(g.noEvent(P.EV_SCAN_RESULT, 1200) { it.string() == BtEmuAddress.forSlot(0) })
        a.close(); c.close()
    }
}
