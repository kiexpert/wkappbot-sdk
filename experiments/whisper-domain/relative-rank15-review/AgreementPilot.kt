package kr.kivilab.appbot.ui
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
private data class AgreementRow(val split:String,val recipe:String,val condition:String,val label:Int,val path:String)
private data class Score(val status:String,val candidates:List<Pair<Int,Int>>,val tied:Boolean)
fun main(args:Array<String>){
    if(args.isEmpty()){println("Usage: AgreementPilotKt <explicit fixture root> <labels file> <pinned public candidate bank>; no fixtures read");return}
    require(args.size==3)
    val root=BoundedFixturePcm.root(Path.of(args[0]))
    val spellings=BoundedFixturePcm.readLabels(Path.of(args[1]))
    val bank=checkNotNull(Rank15PublicCandidateBundle.load(Files.newInputStream(Path.of(args[2]),NOFOLLOW_LINKS)));check(bank.labelCount==619&&bank.observationCount==4770)
    val rows=BoundedFixturePcm.readText(root.resolve("manifest.tsv"),131072).map{
        val a=it.split('\t');require(a.size==6);require(a[0] in listOf("gallery","calibration","heldout"))
        require(a[1].matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(a[2] in listOf("gallery","silence","noise","weak","weak_noise"))
        require((a[0]=="gallery")== (a[2]=="gallery"))
        val label=a[3].toInt();require(label in 1..spellings.size)
        require(a[4].toInt()==if(a[0]=="gallery")640 else 1792)
        BoundedFixturePcm.resolve(root,a[5]);AgreementRow(a[0],a[1],a[2],label,a[5])
    }
    require(rows.size in 1..1000&&rows.map{it.path}.distinct().size==rows.size&&rows.map{listOf(it.split,it.recipe,it.condition,it.label)}.distinct().size==rows.size)
    val gallery=rows.filter{it.split=="gallery"};require(gallery.isNotEmpty())
    val observed=ArrayList<Rank15CandidateSearch.Observation>()
    val controlled=try {
        for(r in gallery){
            val a=BoundedFixturePcm.read(root,r.path)
            try{
                val sequences=checkNotNull(RelativeRank15Review.describe(a,a.size,640))
                try{check(sequences.legacy.contentEquals(sequences.relative!!));observed.add(Rank15CandidateSearch.Observation(r.label,sequences.legacy.copyOf()))}
                finally{sequences.legacy.fill(0);sequences.relative?.fill(0)}
            }finally{a.fill(0)}
        }
        checkNotNull(Rank15CandidateSearch.build(observed))
    }finally{observed.forEach{it.rank15.fill(0)}}
    val known=gallery.map{it.label}.toSet()
    val test=ShortArray(640){it.toShort()};try{for(prefix in listOf(null,641)){val sequences=checkNotNull(RelativeRank15Review.describe(test,640,prefix));try{check(sequences.relative==null)}finally{sequences.legacy.fill(0);sequences.relative?.fill(0)}}}finally{test.fill(0)}
    println("split\trecipe\tcondition\tlabel\tbank\tknown\tmethod\tstatus\ttop\ttop1\ttop5strict\ttied\tdistance\tmargin\tquery_us\tpcm_unchanged")
    for(r in rows.filter{it.split!="gallery"}){
        val a=BoundedFixturePcm.read(root,r.path)
        try{
            val copy=a.copyOf()
            try{
                val t=System.nanoTime();val s=checkNotNull(RelativeRank15Review.describe(a,a.size,1600));val extraction=System.nanoTime()-t;val expected=spellings[r.label-1]
                try {
                    for((method,codes)in listOf("full" to s.legacy,"E0" to checkNotNull(s.relative))){
                        for(bankName in listOf("controlled","shipped")){
                            val q=System.nanoTime();val score=if(bankName=="controlled"){
                                val result=controlled.query(codes);Score(result.status.name,result.candidates.map{it.canonicalSyllableId to it.distance},result.topTied)
                            }else{val result=bank.reviewAlignedSequence(codes);Score(result.status.name,result.candidates.map{it.label.spelling.code to it.distance},result.topTied)}
                            val elapsed=System.nanoTime()-q;val target=if(bankName=="controlled")r.label else expected.code;val top=score.candidates.firstOrNull();val c=score.candidates.find{it.first==target}
                            val isKnown=if(bankName=="controlled")r.label in known else bank.labelFor(expected)!=null
                            val fields=listOf(r.split,r.recipe,r.condition,r.label,bankName,isKnown,method,score.status,top?.first?:-1,top?.first==target&&!score.tied,c!=null&&score.candidates.count{it.second<=c.second}<=5,score.tied,top?.second?:-1,if(score.candidates.size>=2)score.candidates[1].second-score.candidates[0].second else -1,(elapsed+extraction)/1000,a.contentEquals(copy))
                            check(a.contentEquals(copy));println(fields.joinToString("\t"))
                        }
                    }
                }finally{s.legacy.fill(0);s.relative?.fill(0)}
            }finally{copy.fill(0)}
        }finally{a.fill(0)}
    }
}
