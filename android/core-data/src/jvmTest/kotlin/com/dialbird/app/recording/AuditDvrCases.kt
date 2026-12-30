package com.dialbird.app.recording
import com.dialbird.app.data.db.*
import kotlin.test.*

class AuditDvrCases {
    val now = 1_800_000_000L
    val start = now + 7_200
    val rule = AutoDvrRuleEntity(id="team",label="Lions",ruleType="TEAM", matchQuery="Lions",enabled=true,channelId=null)
    fun channel(id:String,h:Int)=ChannelEntity(channelId=id, sourceId="src",title="Sport $id",tvgIdLower=id,streamRef="https://example.com/$id",heightPx=h)
    fun program(id:String,title:String,duration:Long)=EpgProgramEntity(sourceId="src",tvgIdLower=id,startEpochSec=start,endEpochSec=start+duration,title=title,category="Sports")
    @Test fun previewMustNotDropGame(){
        val plan=AutoDvrRuleEvaluator.planNewProgramsToSchedule(listOf(rule),
            listOf(program("a", "Detroit Lions Briefing",600L),program("b","Detroit Lions at Chicago Bears",10800L)),
            listOf(channel("a",1080),channel("b",720)),emptyList(),now)
        assertTrue(plan.candidates.any { it.channel.channelId=="b" }, "Scheduled "+plan.candidates.map {it.title to it.endEpochSec-it.startEpochSec})
    }
}
