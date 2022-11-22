package dev.onvoid.webrtc.utils;


import java.io.*;

/**
 * @company 上海道枢信息科技-->
 * @anthor created by jingzhanwu
 * @date 2019/4/8 0008
 * @change
 * @describe 库文件加载工具类
 **/
public class LibraryUtil {

    /**
     * 加载pjsua2 依赖的dll库，加载顺序一定不能变
     */
    public static void loadLib(String libName) {
        try {
            System.out.println("Library "+libName+" loaded");
            System.loadLibrary(libName);
        }catch(Exception e){
            e.printStackTrace();
        }
    }


//    public synchronized static void loadLib(String libName) throws IOException {
//        String systemType = System.getProperty("os.name");
//        //String libExtension = (systemType.toLowerCase().indexOf("win")!=-1)?".dll" : ".so";
//        String libFullName = libName;
//        String nativeTempDir = System.getProperty("java.io.tmpdir");
//        InputStream in = null;
//        BufferedInputStream reader = null;
//        FileOutputStream writer = null;
//        File extractedLibFile = new File(nativeTempDir+ File.separator+libFullName);
//        if(!extractedLibFile.exists()){
//        try {
//                in = LibraryUtil.class.getResourceAsStream("/" + libFullName);
//                if(in==null) in = LibraryUtil.class.getResourceAsStream(libFullName);
//                LibraryUtil.class.getResource(libFullName);
//                reader = new BufferedInputStream(in);
//                writer = new FileOutputStream(extractedLibFile);
//                byte[] buffer = new byte[1024];
//                while (reader.read(buffer) > 0){
//                    writer.write(buffer);
//                    buffer = new byte[1024];
//                }
//            }catch (IOException e){
//                e.printStackTrace();
//            }finally{
//                if(in!=null)
//                    in.close();
//                if(writer!=null)
//                    writer.close();
//            }
//        }
//        System.load(extractedLibFile.toString());
//    }
}
