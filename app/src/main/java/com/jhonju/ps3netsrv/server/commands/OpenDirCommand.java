package com.jhonju.ps3netsrv.server.commands;

import com.jhonju.ps3netsrv.server.Context;
import com.jhonju.ps3netsrv.server.exceptions.PS3NetSrvException;
import com.jhonju.ps3netsrv.server.io.IFile;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;

public class OpenDirCommand extends FileCommand {

    public OpenDirCommand(Context ctx, short filePathLength) {
        super(ctx, filePathLength);
    }

    @Override
    public void executeTask() throws PS3NetSrvException, IOException {
        ctx.setDirectories(null);
        Set<IFile> files = resolveDirectoryPath(receivePath());
        if (files.isEmpty() || !files.iterator().next().isDirectory()) {
            Context.closeFiles(files);
            send(ERROR_CODE_BYTEARRAY);
            return;
        }
        Set<IFile> directories = new LinkedHashSet<>();
        for (IFile file : files) {
            if (file.isDirectory()) {
                directories.add(file);
            } else {
                Context.closeFile(file);
            }
        }
        ctx.setDirectories(directories);
        send(SUCCESS_CODE_BYTEARRAY);
    }
}
