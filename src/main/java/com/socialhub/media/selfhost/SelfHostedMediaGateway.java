package com.socialhub.media.selfhost;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;

@RestController
public final class SelfHostedMediaGateway {
    private final SelfHostedMedia media;
    public SelfHostedMediaGateway(SelfHostedMedia media){this.media=media;}
    @RequestMapping(path=LocalMediaStore.PREFIX+"/fetch/{workspace}/{key}/{file}",method={RequestMethod.GET,RequestMethod.HEAD})
    public ResponseEntity<Void> fetch(@PathVariable("workspace") String workspace,@PathVariable("key") String key,
            @PathVariable("file") String file,@RequestParam("exp") String exp,@RequestParam("sig") String sig){
        try{
            var a=media.fetch(workspace,key,file,exp,sig);
            return ResponseEntity.ok().header("X-Accel-Redirect","/_socialhub_media_internal/"+a.relative())
                    .header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").build();
        }catch(IOException|RuntimeException e){return ResponseEntity.notFound().build();}
    }
}
