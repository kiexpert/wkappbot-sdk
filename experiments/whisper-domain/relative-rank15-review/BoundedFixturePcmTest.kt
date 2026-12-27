package kr.kivilab.appbot.ui
import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
fun main(){
    val temp=Files.createTempDirectory("relative-review-path-proof")
    try{
        val root=Files.createDirectory(temp.resolve("fixtures"));val outside=temp.resolve("outside.pcm")
        Files.write(outside,ByteArray(1024){4});Files.write(root.resolve("good.pcm"),ByteArray(1024){1})
        Files.createSymbolicLink(root.resolve("link.pcm"),outside)
        Files.write(root.resolve("odd.pcm"),ByteArray(1025));RandomAccessFile(root.resolve("large.pcm").toFile(),"rw").use{it.setLength(576002)}
        check(BoundedFixturePcm.read(root,"good.pcm").size==512)
        val bad=listOf("../outside.pcm",outside.toString(),"nested/good.pcm","nested\\good.pcm","link.pcm","odd.pcm","large.pcm")
        for(name in bad){var rejected=false;try{BoundedFixturePcm.read(root,name)}catch(_:Exception){rejected=true};check(rejected){"invalid fixture admitted"}}
        val symlinkRoot=temp.resolve("linked-root");Files.createSymbolicLink(symlinkRoot,root)
        var rejectedRoot=false;try{BoundedFixturePcm.root(symlinkRoot)}catch(_:Exception){rejectedRoot=true};check(rejectedRoot)
        val parent=Files.createDirectory(temp.resolve("real-parent"));Files.createDirectory(parent.resolve("sub"));val linkParent=temp.resolve("linked-parent");Files.createSymbolicLink(linkParent,parent)
        var rejectedAncestor=false;try{BoundedFixturePcm.root(linkParent.resolve("sub"))}catch(_:Exception){rejectedAncestor=true};check(rejectedAncestor)
        val labels=root.resolve("labels.txt");Files.writeString(labels,"가\n나\n");check(BoundedFixturePcm.readLabels(labels)==listOf('가','나'))
        for(label in listOf("A","中","\u0001")){Files.writeString(labels,label+"\n");var badLabel=false;try{BoundedFixturePcm.readLabels(labels)}catch(_:Exception){badLabel=true};check(badLabel)}
        for(size in listOf(1,3)){
            var rejected=false;val buf=ByteArray(2)
            try{BoundedFixturePcm.readExact(ByteArrayInputStream(ByteArray(size)),buf)}catch(_:Exception){rejected=true}finally{buf.fill(0)}
            check(rejected)
        }
        println("PASS fixture basename/read: valid1, rejected7 + symlink root/ancestor + invalid labels3 + short/extra stream2; bounded allocation")
    }finally{Files.walk(temp).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
}
