"""Execute the production transport against fake Android sockets; no Bluetooth hardware."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]

def _resolve_java():
    cand = os.environ.get("JAVA_HOME")
    if cand:
        javac = Path(cand) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
        if javac.exists():
            try:
                res = subprocess.run([str(javac), "-version"], capture_output=True, text=True)
                if "1.8" not in (res.stdout + res.stderr):
                    return Path(cand) / "bin"
            except Exception:
                pass
    return Path("C:/Program Files/Android/Android Studio/jbr/bin")

JAVA = _resolve_java()

STUBS = {
    "BluetoothDevice": """
package android.bluetooth;
public class BluetoothDevice {
 public final String address; public int channel=-1;
 public BluetoothDevice(String a){address=a;}
 public String getAddress(){return address;} public int getBondState(){return 12;}
 public BluetoothSocket createRfcommSocket(int c){channel=c;return new BluetoothSocket(this);}
 public BluetoothSocket createRfcommSocketToServiceRecord(java.util.UUID u){return new BluetoothSocket(this);}
 public BluetoothSocket createInsecureRfcommSocketToServiceRecord(java.util.UUID u){throw new AssertionError("security downgrade");}
}
""",
    "BluetoothSocket": """
package android.bluetooth;
public class BluetoothSocket {
 public boolean closed,connected; private final BluetoothDevice peer;
 public BluetoothSocket(BluetoothDevice d){peer=d;}
 public void close()throws java.io.IOException{closed=true;}
 public void connect()throws java.io.IOException{if(closed)throw new java.io.IOException();connected=true;}
 public boolean isConnected(){return connected && !closed;}
 public BluetoothDevice getRemoteDevice(){return peer;}
}
""",
    "BluetoothServerSocket": """
package android.bluetooth;
public class BluetoothServerSocket {
 public boolean closed; public final BluetoothSocket accepted;
 public BluetoothServerSocket(BluetoothDevice d){accepted=new BluetoothSocket(d);}
 public BluetoothSocket accept(int timeout)throws java.io.IOException{if(closed)throw new java.io.IOException();accepted.connected=true;return accepted;}
 public void close()throws java.io.IOException{closed=true;}
}
""",
    "BluetoothAdapter": """
package android.bluetooth;
public class BluetoothAdapter {
 public int registrations; public BluetoothServerSocket server; public BluetoothDevice peer;
 public int getState(){return 12;} public boolean isDiscovering(){return false;}
 public boolean cancelDiscovery(){return true;}
 public BluetoothServerSocket listenUsingRfcommWithServiceRecord(String n,java.util.UUID u){
  if(!n.equals("CarBridge Probe") && !n.equals("Wireless CarPlay"))throw new AssertionError();
  registrations++;server=new BluetoothServerSocket(peer);return server;
 }
 public BluetoothServerSocket listenUsingInsecureRfcommWithServiceRecord(String n,java.util.UUID u){
  if(!n.equals("Wireless CarPlay"))throw new AssertionError();
  registrations++;server=new BluetoothServerSocket(peer);return server;
 }
}
""",
}

HARNESS = """
import android.bluetooth.*;
import dev.carbridge.probe.data.BluetoothTransport;
public class TransportTests {
 static int count; static void check(boolean b){count++;if(!b)throw new AssertionError("check "+count);}
 public static void main(String[] args)throws Exception{
  BluetoothDevice car=new BluetoothDevice("00:11:22:33:62:36");
  BluetoothAdapter adapter=new BluetoothAdapter();adapter.peer=car;
  BluetoothTransport inbound=new BluetoothTransport((s,d)->{}),outbound=new BluetoothTransport((s,d)->{});
  BluetoothSocket accepted=inbound.listen(adapter,car,30000,true,()->{
   check(adapter.registrations==1 && !adapter.server.closed);
   try{BluetoothSocket active=outbound.connectBootstrap(adapter,car);
    check(adapter.registrations==1 && active.connected && car.channel==4);
    outbound.resetSocket();check(!outbound.isConnected() && active.closed && !adapter.server.closed);
    BluetoothSocket retried=outbound.connectBootstrap(adapter,car);
    check(retried.connected && outbound.isConnected() && retried!=active);
    outbound.close();check(retried.closed && !outbound.isConnected() && !adapter.server.closed);
    try{outbound.connectBootstrap(adapter,car);throw new AssertionError();}
    catch(java.io.IOException expected){check(!outbound.isConnected());}
   }catch(Exception e){throw new AssertionError(e);}
  });
  check(!accepted.closed && !adapter.server.closed && inbound.isConnected());
  inbound.close();check(accepted.closed && adapter.server.closed && !inbound.isConnected());
  BluetoothTransport canceled=new BluetoothTransport((s,d)->{});canceled.close();
  try{canceled.listen(adapter,car,30000,true,()->{throw new AssertionError("callback after cancellation");});throw new AssertionError();}
  catch(java.io.IOException expected){check(adapter.server.closed);}
  BluetoothDevice other=new BluetoothDevice("00:11:22:33:00:00");
  int before=adapter.registrations;
  BluetoothTransport multibrand=new BluetoothTransport((s,d)->{});
  try{BluetoothSocket mb=multibrand.connectBootstrap(adapter,other);
   check(adapter.registrations==before && other.channel==-1 && mb.connected && multibrand.isConnected());
  }finally{multibrand.close();}
  adapter.peer=other;
  BluetoothTransport wrong=new BluetoothTransport((s,d)->{});
  try{wrong.listen(adapter,car,30000,true);throw new AssertionError();}
  catch(java.io.IOException expected){check(adapter.server.closed && adapter.server.accepted.closed);}
  finally{wrong.close();}
  System.out.println("PASS "+count+" transport checks");
 }
}
"""


class BluetoothTransportTests(unittest.TestCase):
    def test_production_listener_and_bootstrap_ownership(self):
        suffix = ".exe" if os.name == "nt" else ""
        javac, java = JAVA / ("javac" + suffix), JAVA / ("java" + suffix)
        if not javac.exists():
            self.skipTest("JDK required")
        with tempfile.TemporaryDirectory(prefix="carbridge-transport-") as temporary:
            directory = Path(temporary)
            stub_dir = directory / "android/bluetooth"
            stub_dir.mkdir(parents=True)
            for name, source in STUBS.items():
                (stub_dir / (name + ".java")).write_text(source, encoding="utf-8")
            harness = directory / "TransportTests.java"
            harness.write_text(HARNESS, encoding="utf-8")
            sources = list(stub_dir.glob("*.java")) + list((ROOT / "src/dev/carbridge/probe/domain").glob("*.java"))
            sources += [ROOT / "src/dev/carbridge/probe/data/BluetoothTransport.java", harness]
            compiled = subprocess.run([str(javac), "-encoding", "UTF-8", "--release", "11", "-d", str(directory)] + list(map(str, sources)), capture_output=True, text=True, timeout=30)
            self.assertEqual(compiled.returncode, 0, compiled.stderr)
            result = subprocess.run([str(java), "-cp", str(directory), "TransportTests"], capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("PASS 11 transport checks", result.stdout)


if __name__ == "__main__":
    unittest.main()
