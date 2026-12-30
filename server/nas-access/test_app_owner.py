"""仅用测试身份校验 App 内管理、切换身份和拒绝路径。"""
import json
import test_control as base
from protocol import random_id
from control import Control


class AppOwnerTest(base.ControlTest):
    with_manager = True
    test_identity = test_parallel = test_owner = test_proof = None

    async def sign_in(self, client, writer=True):
        data = dict(client.info, username="writer" if writer else "test", appOwner=True)
        info = await self.request("/login", data, "", c=client)
        self.assertEqual(info["owner"],writer)
        if writer:
            self.assertNotIn("write-upstream", json.dumps(info))
        auth = info["vpsToken"]
        reg = await self.request("/devices/register",
            dict(grant=info["grant"],operation=random_id()),auth,c=client)
        return reg,auth

    async def test_only_bound_enabled_writer(self):
        for key,value in [("role",1),("role",2),("disabled",True),("id",9),("permission",1)]:
            old=self.writer[key]
            self.writer[key]=value
            await self.request("/login",dict(self.c.info,username="writer",appOwner=True),"",403)
            self.writer[key]=old
        await self.request("/login",dict(self.c.info,username="writer"),"",403)
        self.assertEqual((await self.web.get("/files/nas-api/v1/manage")).status,404)
        self.assertEqual((await self.web.post("/files/nas-api/v1/owner")).status,404)
        watch,token=await self.sign_in(self.c)
        data=dict(actor=watch["device"],action="list",homeId="house")
        await self.request("/devices/manage",data,"write-upstream",401)
        await self.request("/devices/manage",data,token,401,c=base.Client())
        await self.request("/devices/manage",dict(data,homeId="other"),token,403)
        self.writer["disabled"]=True
        await self.request("/devices/manage",data,token,403)
        self.writer["disabled"]=False
        await self.request("/devices/manage",data,token)
        _,second=await self.sign_in(self.c)
        await self.request("/devices/manage",data,token,401)
        await self.request("/devices/manage",data,second)

    async def test_switch_and_manage(self):
        self.c.info["app"]="downloader"
        reg,old=await self.sign_in(self.c,False)
        did=reg["device"]
        listing=dict(actor=did,homeId="house",action="list")
        await self.request("/devices/manage",listing,old,403)
        self.cfg["p2pTrialDevices"]=[did]
        same,token=await self.sign_in(self.c)
        self.assertEqual(reg,same)
        self.assertIsNotNone(self.control.owner_session(did,token))
        self.assertEqual(self.control.device(did)["uid"],7)
        await self.request("/devices/current/config",dict(device=did,homeId="house",revision=1),old,403)
        grant=dict(listing,action="grant",device=did,revision=2,operation=random_id())
        for _ in range(2):
            data=await self.request("/devices/manage",grant,token)
            self.assertTrue(data["fresh"])
            self.assertTrue(data["devices"][0]["backup"])
        await self.request("/devices/manage",dict(grant,operation=random_id()),token,409)
        await self.request("/devices/manage",dict(grant,action="revoke",revision=3,operation=random_id()),token,403)
        other=Control(self.cfg,self.http)
        self.addCleanup(other.db.close)
        self.assertEqual(other.owner_session(did,token)["device"],did)
        with self.control.db:
            self.control.db.execute("UPDATE owner_session SET verified=0")
        self.assertFalse((await self.request("/devices/manage",listing,token))["fresh"])
        await self.request("/devices/manage",dict(grant,revision=3,action="withdraw",operation=random_id()),token,401)
        self.assertEqual((await self.sign_in(self.c,False))[0],reg)
        self.assertFalse(self.control.device(did)["backup"])
        await self.request("/devices/manage",listing,token,403)

    async def test_other_device(self):
        actor,token=await self.sign_in(self.c)
        other=base.Client()
        watch,other_token=await self.sign_in(other)
        action=dict(homeId="house",actor=actor["device"],device=watch["device"],
                    revision=1,operation=random_id(),action="grant")
        await self.request("/devices/manage",action,token,403)
        revoke=dict(action,action="revoke")
        result=await self.request("/devices/manage",revoke,token)
        self.assertIn("revoking",[d["state"] for d in result["devices"]])
        await self.request("/devices/manage",dict(action,actor=watch["device"],action="list"),
                           other_token,403,c=other)
        await self.request("/devices/manage",dict(action,action="list"),token)
